package com.cognizaunce.miracastreceiver.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.view.KeyEvent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cognizaunce.miracastreceiver.R
import com.cognizaunce.miracastreceiver.discovery.DeviceInfoProvider
import com.cognizaunce.miracastreceiver.discovery.MdnsAdvertiser
import com.cognizaunce.miracastreceiver.service.CastReceiverService
import com.cognizaunce.miracastreceiver.service.ReceiverStatus
import com.cognizaunce.miracastreceiver.util.AppSettings
import com.cognizaunce.miracastreceiver.utils.NetworkUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import android.widget.TextView
import android.widget.ProgressBar

/**
 * Main activity - waits for cast connections
 */
class MainActivity : AppCompatActivity() {

    private lateinit var mdnsAdvertiser: MdnsAdvertiser
    private lateinit var deviceInfoProvider: DeviceInfoProvider

    private lateinit var tvDeviceName: TextView
    private lateinit var tvDeviceIp: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvMiracastStatus: TextView
    private lateinit var startupProgress: ProgressBar
    private lateinit var settingsMenu: ReceiverSettingsMenu
    private lateinit var deviceNameDialog: DeviceNameDialog
    private val nameListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_RECEIVER_NAME) {
            tvDeviceName.text = deviceInfoProvider.getDeviceName()
            mdnsAdvertiser.stopMiracastAdvertising()
            startAdvertising()
        }
    }

    /** Do not stack the overlay prompt on the location prompt */
    private var wifiPermissionPending = false
    private var overlayPromptShown = false

    companion object {
        private const val REQUEST_CODE_PERMISSIONS = 1001

        /**
         * Dangerous permissions for Wi-Fi Direct, requested at runtime.
         *
         * Without them `WifiP2pManager.createGroup()` throws SecurityException: no Miracast
         * (AirPlay / DLNA unaffected). Android 13+ uses NEARBY_WIFI_DEVICES instead of location.
         */
        private val WIFI_DIRECT_PERMISSIONS: Array<String>
            get() = if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                // Android 12+ rejects FINE alone; request both
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initServices()
        initViews()
        AppSettings.observe(this, nameListener)
        // Language change recreates this screen (savedInstanceState set); do not prompt again
        if (savedInstanceState == null) {
            requestWifiDirectPermissions()
        } else {
            overlayPromptShown = true
        }
        checkNetworkAndStart()
    }

    private fun requestWifiDirectPermissions() {
        val permissions = WIFI_DIRECT_PERMISSIONS
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            Timber.i("Requesting Wi-Fi Direct permissions: $missing")
            wifiPermissionPending = true
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_CODE_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE_PERMISSIONS) return
        wifiPermissionPending = false

        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            // Granted after the service started: restart it to re-init Wi-Fi Direct
            Timber.i("Wi-Fi Direct permissions granted, restarting cast service")
            startCastService()
        } else {
            Timber.w("Wi-Fi Direct permissions denied — Miracast unavailable")
            tvStatus.text = getString(R.string.status_permission_denied)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!wifiPermissionPending) promptOverlayPermissionIfNeeded()
    }

    /**
     * "Display over other apps" permission.
     *
     * Android 10+ blocks background activity starts, even from a foreground service. After boot
     * or Home, the player is silently blocked: audio and decoding run,
     * but the screen stays empty. This permission exempts the app.
     */
    private fun promptOverlayPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (overlayPromptShown || Settings.canDrawOverlays(this)) return
        overlayPromptShown = true

        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_permission_title)
            .setMessage(R.string.overlay_permission_message)
            .setPositiveButton(R.string.overlay_permission_open) { _, _ -> openOverlaySettings() }
            .setNegativeButton(R.string.overlay_permission_later, null)
            .show()
    }

    private fun openOverlaySettings() {
        val withPackage = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        // Some TVs reject the Intent with a package name; fall back to the list
        val intents = listOf(withPackage, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                Timber.w("Overlay settings not available: ${intent.data}")
            }
        }
        Timber.w("No overlay permission settings page on this device")
        Toast.makeText(
            this,
            getString(R.string.overlay_settings_missing, packageName),
            Toast.LENGTH_LONG
        ).show()
    }

    private fun initServices() {
        deviceInfoProvider = DeviceInfoProvider(this)
        mdnsAdvertiser = MdnsAdvertiser(this)
    }

    private fun initViews() {
        tvDeviceName = findViewById(R.id.tv_device_name)
        tvDeviceIp = findViewById(R.id.tv_device_ip)
        tvStatus = findViewById(R.id.tv_status)
        tvMiracastStatus = findViewById(R.id.tv_miracast_status)
        startupProgress = findViewById(R.id.startup_progress)
        val gear = findViewById<View>(R.id.button_settings)
        settingsMenu = ReceiverSettingsMenu(this, gear)
        gear.setOnClickListener { settingsMenu.toggle() }

        // Set the device name
        val deviceName = deviceInfoProvider.getDeviceName()
        tvDeviceName.text = deviceName
        deviceNameDialog = DeviceNameDialog(this)
        tvDeviceName.setOnClickListener { deviceNameDialog.show() }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            settingsMenu.toggle()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun checkNetworkAndStart() {
        if (!NetworkUtils.isNetworkAvailable(this)) {
            tvStatus.text = getString(R.string.status_no_network)
            Timber.w("Network not available")
        }

        if (!NetworkUtils.isWifiConnected(this)) {
            tvStatus.text = getString(R.string.status_no_wifi)
            Timber.w("WiFi not connected")
        }

        // Get the IP address
        val ipAddress = NetworkUtils.getLocalIpAddress(this)
        if (ipAddress != null) {
            tvDeviceIp.text = getString(R.string.device_ip, ipAddress)
            Timber.i("Local IP: $ipAddress")
        } else {
            tvDeviceIp.text = getString(R.string.device_ip, getString(R.string.device_ip_fetching))
        }

        // Start the service
        startCastService()
        startAdvertising()

        // Update the status
        updateStatus()
    }

    private fun startCastService() {
        val intent = Intent(this, CastReceiverService::class.java)
        startService(intent)
        Timber.i("Cast receiver service started")
    }

    private fun startAdvertising() {
        val deviceInfo = deviceInfoProvider.getDeviceInfo()
        val deviceName = deviceInfoProvider.getDeviceName()
        val macAddress = NetworkUtils.getMacAddress()

        // AirPlay is advertised by CastReceiverService/AirPlayReceiver only.
        // Do not register a second _airplay._tcp service here: duplicate AirPlay mDNS
        // records with different TXT capabilities can make iOS connect with the wrong
        // protocol path and never send the mirroring video SETUP.

        // Advertise the custom Miracast service (for custom Android senders)
        mdnsAdvertiser.startAdvertising(
            serviceName = deviceName,
            port = 8080,
            deviceInfo = deviceInfo
        )

        Timber.i("Started AirPlay and Miracast advertising: $deviceName")
    }

    private fun updateStatus() {
        lifecycleScope.launch {
            while (true) {
                val service = ReceiverStatus.service
                val miracast = ReceiverStatus.miracast
                tvStatus.setText(when (service) {
                    ReceiverStatus.Service.STARTING -> R.string.status_service_starting
                    ReceiverStatus.Service.WAITING_NETWORK -> R.string.status_waiting_network
                    ReceiverStatus.Service.RUNNING -> R.string.status_receiver_running
                    ReceiverStatus.Service.STOPPED -> R.string.status_receiver_stopped
                })
                tvMiracastStatus.visibility = if (service == ReceiverStatus.Service.RUNNING ||
                    service == ReceiverStatus.Service.WAITING_NETWORK) View.VISIBLE else View.GONE
                tvMiracastStatus.setText(when (miracast) {
                    ReceiverStatus.Miracast.CHECKING -> R.string.status_miracast_checking
                    ReceiverStatus.Miracast.ADVERTISING -> R.string.status_miracast_advertising
                    ReceiverStatus.Miracast.SYSTEM_MANAGED -> R.string.status_miracast_system
                    ReceiverStatus.Miracast.ROOT_REQUIRED -> R.string.status_miracast_root_required
                    ReceiverStatus.Miracast.SETUP_FAILED -> R.string.status_miracast_failed
                    ReceiverStatus.Miracast.UNSUPPORTED -> R.string.status_miracast_unsupported
                    ReceiverStatus.Miracast.PERMISSION_REQUIRED -> R.string.status_miracast_permission
                    ReceiverStatus.Miracast.WIFI_DISABLED -> R.string.status_miracast_wifi_disabled
                })
                startupProgress.visibility = if (service == ReceiverStatus.Service.STARTING ||
                    service == ReceiverStatus.Service.WAITING_NETWORK ||
                    (service == ReceiverStatus.Service.RUNNING && miracast == ReceiverStatus.Miracast.CHECKING))
                    View.VISIBLE else View.GONE
                delay(2000)
            }
        }
    }

    override fun onStop() {
        settingsMenu.close()
        deviceNameDialog.close()
        super.onStop()
    }

    override fun onDestroy() {
        AppSettings.unobserve(this, nameListener)
        super.onDestroy()
        mdnsAdvertiser.stopAdvertising()
        Timber.i("MainActivity destroyed")
    }
}
