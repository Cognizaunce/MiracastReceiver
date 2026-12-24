package com.cognizaunce.miracastreceiver.service

import android.app.Notification
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import com.cognizaunce.miracastreceiver.dlna.isImageUri
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.content.BroadcastReceiver
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.cognizaunce.miracastreceiver.R
import com.cognizaunce.miracastreceiver.cast.CastPlayerBridge
import com.cognizaunce.miracastreceiver.cast.GoogleCastReceiver
import com.cognizaunce.miracastreceiver.airplay.AirPlayCapabilities
import com.cognizaunce.miracastreceiver.airplay.fitMirrorResolution
import com.cognizaunce.miracastreceiver.airplay.orientMirrorResolution
import com.cognizaunce.miracastreceiver.airplay.AirPlayReceiver
import com.cognizaunce.miracastreceiver.discovery.DeviceInfoProvider
import com.cognizaunce.miracastreceiver.dlna.DlnaMediaRenderer
import com.cognizaunce.miracastreceiver.dlna.SsdpServer
import com.cognizaunce.miracastreceiver.dlna.UpnpHttpServer
import com.cognizaunce.miracastreceiver.miracast.WfdRootHelper
import com.cognizaunce.miracastreceiver.BuildConfig
import com.cognizaunce.miracastreceiver.miracast.WfdServer
import com.cognizaunce.miracastreceiver.miracast.WifiDirectManager
import com.cognizaunce.miracastreceiver.util.AppLanguage
import com.cognizaunce.miracastreceiver.util.AppSettings
import android.content.SharedPreferences
import com.cognizaunce.miracastreceiver.utils.NetworkUtils
import timber.log.Timber
import java.util.UUID
import com.cognizaunce.miracastreceiver.service.PlaybackSessionManager.Source

/**
 * Background service that receives casts
 * Keeps listening for casts in the background
 */
class CastReceiverService : Service() {

    companion object {
        /** Set by BootReceiver: started from the boot broadcast. */
        const val EXTRA_FROM_BOOT = "from_boot"

        private const val ACTION_STOP_CAST = "com.cognizaunce.miracastreceiver.STOP_CAST"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cast_receiver_service"
        private const val ACTION_UPDATE_POSITION = "com.cognizaunce.miracastreceiver.ACTION_UPDATE_POSITION"
        private const val ACTION_PLAYBACK_STOPPED = "com.cognizaunce.miracastreceiver.ACTION_PLAYBACK_STOPPED"

        /** LAN receivers' IP polling interval. */
        private const val NETWORK_RETRY_INTERVAL_MS = 5_000L
        // Serialize root commands and cleanup without blocking the service/UI thread.
        private val wfdRootExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    }

    private lateinit var airPlayReceiver: AirPlayReceiver
    private lateinit var dlnaRenderer: DlnaMediaRenderer
    private lateinit var castPlayerBridge: CastPlayerBridge
    private lateinit var googleCastReceiver: GoogleCastReceiver
    private lateinit var ssdpServer: SsdpServer
    private lateinit var upnpHttpServer: UpnpHttpServer
    private lateinit var wfdServer: WfdServer
    private lateinit var wifiDirectManager: WifiDirectManager
    /** LAN receivers started; stops repeated onStartCommand from creating more. */
    private var servicesStarted = false
    private var miracastStarted = false
    private lateinit var deviceUuid: String
    private var airPlayPlayerStarted = false
    private var airPlaySession: PlaybackSessionManager.Session? = null

    /** initReceivers() has run; lateinit fields are off limits before that. */
    private var initialized = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkWaitRunnable: Runnable? = null
    @Volatile private var stopping = false
    private var rootAdvertisingActive = false
    private var rootAdvertisingPending = false
    private var rootAdvertisingAttempted = false
    private var p2pFailure: ReceiverStatus.Miracast? = null
    private var p2pGroupReady = false
    private var airPlayLandscapeResolution = 1920 to 1080
    private val nameListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_RECEIVER_NAME && miracastStarted && !stopping) {
            wifiDirectManager.updateDeviceName(DeviceInfoProvider(this).getDeviceName())
            syncRootDeviceName()
        }
        if (key == AppSettings.KEY_RECEIVER_NAME && initialized && !stopping) {
            val name = DeviceInfoProvider(this).getDeviceName()
            airPlayReceiver.updateDisplayName(name)
            upnpHttpServer.updateDisplayName(name)
            ssdpServer.refreshAdvertisement()
            googleCastReceiver.updateDisplayName(name)
        }
        if (key == AppSettings.KEY_AIRPLAY_PORTRAIT_DISPLAY && initialized && !stopping) {
            val (width, height) = orientMirrorResolution(airPlayLandscapeResolution.first,
                airPlayLandscapeResolution.second, AppSettings.isAirPlayPortraitDisplay(this))
            airPlayReceiver.updateDisplayResolution(width, height)
        }
    }

    private val playerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Miracast can be playing before any LAN receiver has been initialized.
            if (!initialized && intent?.action != "com.cognizaunce.miracastreceiver.DISCONNECT_SENDER") return
            when (intent?.action) {
                CastPlayerBridge.ACTION_STATE -> castPlayerBridge.onState(intent)
                "com.cognizaunce.miracastreceiver.DISCONNECT_SENDER" -> {
                    val owner = intent.getLongExtra(PlaybackSessions.EXTRA_SESSION, -1L)
                    if (owner == -1L || !PlaybackSessions.isCurrent(owner)) return
                    PlaybackSessions.end(owner)
                }
                ACTION_UPDATE_POSITION -> {
                    val position = intent.getLongExtra("position", 0L)
                    val duration = intent.getLongExtra("duration", 0L)
                    val isPlaying = intent.getBooleanExtra("is_playing", false)
                    val sessionId = intent.getLongExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, -1L)
                    dlnaRenderer.onPlayerPosition(sessionId, position, duration, isPlaying)
                    Timber.d("Player position updated: $position / $duration")
                }
                ACTION_PLAYBACK_STOPPED -> {
                    val sessionId = intent.getLongExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, -1L)
                    val releaseMedia = intent.getBooleanExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_RELEASE_DLNA_MEDIA, false)
                    if (dlnaRenderer.onPlayerStopped(sessionId, releaseMedia)) {
                        upnpHttpServer.notifyAvTransportChanged()
                    }
                }
            }
        }
    }

    /** Notifications, default DLNA title etc. follow the in-app language */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate() {
        ReceiverStatus.service = ReceiverStatus.Service.STARTING
        ReceiverStatus.miracast = ReceiverStatus.Miracast.CHECKING
        super.onCreate()
        AppSettings.observe(this, nameListener)
        registerPlayerStateReceiver()
        Timber.i("CastReceiverService created")
        createNotificationChannel()
        // startForeground is in onStartCommand: the type depends on a boot start
        // (Android 15+ forbids mediaPlayback from BOOT_COMPLETED).
    }

    /**
     * Init LAN receivers. DLNA/SSDP need the local IP to bind,
     * so this runs once, after [startWhenNetworkReady] has it.
     */
    private fun initReceivers() {
        if (initialized) return
        initialized = true

        // Initialize the device UUID
        deviceUuid = generateDeviceUuid()

        // A 4K display alone is insufficient: macOS may choose HEVC even when the
        // receiver has only advertised AVC. Keep AVC-only hardware within 1080p.
        val displayResolution = getBestDisplayResolution()
        airPlayLandscapeResolution = if (AirPlayCapabilities.hardwareHevc4k) {
            displayResolution
        } else {
            fitMirrorResolution(displayResolution.first, displayResolution.second, 1920, 1080)
        }
        val mirrorResolution = orientMirrorResolution(airPlayLandscapeResolution.first,
            airPlayLandscapeResolution.second, AppSettings.isAirPlayPortraitDisplay(this))
        val deviceName = DeviceInfoProvider(this).getDeviceName()
        Timber.i("AirPlay mirror advertised resolution: ${mirrorResolution.first}x${mirrorResolution.second}")

        // Init the AirPlay 2 receiver (from PhairPlay, iOS mirroring)
        airPlayReceiver = AirPlayReceiver(
            context = this,
            displayName = deviceName,
            mirrorWidth = mirrorResolution.first,
            mirrorHeight = mirrorResolution.second,
            audioEnabled = true,
            onPlaybackRequested = {
                PlaybackSessions.onMain {
                    if (PlaybackSessions.current(Source.AIRPLAY) == null) {
                        airPlaySession = PlaybackSessions.begin(this, Source.AIRPLAY) {
                            airPlaySession = null
                            airPlayPlayerStarted = false
                            airPlayReceiver.disconnectSender()
                        }
                    }
                    airPlaySession?.id ?: -1L
                }
            },
            videoSurfaceProvider = { com.cognizaunce.miracastreceiver.ui.PlayerActivity.airPlaySurface },
            onStateChanged = { state ->
                Timber.i("AirPlay state: $state")
                if (state == com.cognizaunce.miracastreceiver.airplay.AirPlayState.CONNECTED && !airPlayPlayerStarted &&
                    airPlaySession?.id?.let { PlaybackSessions.isCurrent(it) } == true) {
                    airPlayPlayerStarted = true
                    val intent = Intent(this, com.cognizaunce.miracastreceiver.ui.PlayerActivity::class.java).apply {
                        putExtra(PlaybackSessions.EXTRA_SESSION, airPlaySession?.id ?: -1L)
                        putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_TITLE, getString(R.string.title_iphone_mirror))
                        putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_IS_AIRPLAY_MIRROR, true)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                    startActivity(intent)
                }
            },
            onSessionEnded = { ended ->
                PlaybackSessions.end(ended, disconnect = false)
                if (airPlaySession?.id == ended) {
                    airPlaySession = null
                    airPlayPlayerStarted = false
                }
            },
            onSenderNameChanged = { sender -> Timber.i("AirPlay sender: $sender") }
        )

        // Initialize the DLNA/UPnP services
        initDlnaServices()
        castPlayerBridge = CastPlayerBridge(this)
        googleCastReceiver = GoogleCastReceiver(this, deviceName, deviceUuid, castPlayerBridge.session)
    }

    private fun registerPlayerStateReceiver() {
        val playerStateFilter = IntentFilter().apply {
            addAction(CastPlayerBridge.ACTION_STATE)
            addAction("com.cognizaunce.miracastreceiver.DISCONNECT_SENDER")
            addAction(ACTION_UPDATE_POSITION)
            addAction(ACTION_PLAYBACK_STOPPED)
        }
        // ContextCompat: the overload with flags is API 26+;
        // a direct call crashes Android 5/6/7 (NoSuchMethodError).
        ContextCompat.registerReceiver(
            this, playerStateReceiver, playerStateFilter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun getBestDisplayResolution(): Pair<Int, Int> {
        // Display.getSupportedModes / getMode are API 23+, minSdk is 21.
        // Called in onCreate, so a direct call crashes older versions;
        // Android 5.x uses displayMetrics (less precise, good enough).
        var width = resources.displayMetrics.widthPixels
        var height = resources.displayMetrics.heightPixels

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val display = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
            val mode = display?.supportedModes
                ?.maxByOrNull { it.physicalWidth * it.physicalHeight }
                ?: display?.mode
            if (mode != null) {
                width = mode.physicalWidth
                height = mode.physicalHeight
            }
        }
        val longSide = maxOf(width, height).coerceIn(1280, 3840)
        val shortSide = minOf(width, height).coerceIn(720, 2160)
        return longSide to shortSide
    }

    private fun initWfdServer() {
        wfdServer = WfdServer(this, 7236).apply {
            onSenderDisconnected = { wifiDirectManager.disconnectSender() }
            onConnectionRequested = { clientName, clientAddress ->
                Timber.i("Miracast connection requested: $clientName from $clientAddress")
            }
            onConnectionEstablished = { sessionId ->
                Timber.i("Miracast session established: $sessionId")
            }
            onStreamStarted = { rtpPort ->
                Timber.i("Miracast stream started on RTP port: $rtpPort")
            }
            onStreamStopped = {
                Timber.i("Miracast stream stopped; session owner will release the player")
            }
        }

        // Init Wi-Fi Direct for Windows wireless display discovery
        wifiDirectManager = WifiDirectManager(this, DeviceInfoProvider(this).getDeviceName()).apply {
            onStartupState = stateChanged@{ state ->
                if (stopping) return@stateChanged
                p2pFailure = when (state) {
                    WifiDirectManager.StartupState.STARTING -> null
                    WifiDirectManager.StartupState.UNSUPPORTED -> ReceiverStatus.Miracast.UNSUPPORTED
                    WifiDirectManager.StartupState.PERMISSION_REQUIRED -> ReceiverStatus.Miracast.PERMISSION_REQUIRED
                    WifiDirectManager.StartupState.WIFI_DISABLED -> ReceiverStatus.Miracast.WIFI_DISABLED
                    WifiDirectManager.StartupState.FAILED -> ReceiverStatus.Miracast.SETUP_FAILED
                }
                ReceiverStatus.miracast = p2pFailure ?: ReceiverStatus.Miracast.CHECKING
            }
            onWfdConfigured = {
                if (!stopping && p2pGroupReady && p2pFailure == null) ReceiverStatus.miracast = ReceiverStatus.Miracast.ADVERTISING
            }
            onGroupCreated = { group ->
                Timber.i("Wi-Fi Direct group created for Miracast: ${group.networkName}")
                p2pGroupReady = true
                p2pFailure = null
                advertiseMiracast()
            }
            onDeviceConnected = { device ->
                Timber.i("Miracast device connected: ${device.deviceName}")
            }
        }
    }

    private fun initDlnaServices() {
        val deviceInfoProvider = DeviceInfoProvider(this)
        val localIp = NetworkUtils.getLocalIpAddress(this) ?: "127.0.0.1"

        // Create the DLNA MediaRenderer
        dlnaRenderer = DlnaMediaRenderer()

        // Set the callbacks
        dlnaRenderer.onSetUri = { uri, metadata ->
            Timber.i("DLNA SetURI: $uri")
            val state = dlnaRenderer.getState()
            // Start PlayerActivity and play
            val intent = Intent(this, com.cognizaunce.miracastreceiver.ui.PlayerActivity::class.java).apply {
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_SOURCE_TYPE, "DLNA")
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_DLNA_SESSION_ID, dlnaRenderer.getMediaSessionId())
                if (state.playlist.size > 1) {
                    putStringArrayListExtra(
                        com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_URIS,
                        ArrayList(state.playlist)
                    )
                    putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_START_INDEX, state.currentIndex)
                } else {
                    putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_URI, uri)
                }
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_MEDIA_TITLE, extractTitle(metadata))
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            // SOAP invokes this callback under the renderer lock. Queue arbitration
            // rather than blocking that lock while the main thread stops the old owner.
            val mediaSession = dlnaRenderer.getMediaSessionId()
            mainHandler.post {
                if (stopping || mediaSession != dlnaRenderer.getMediaSessionId()) return@post
                val transport = if (isImageUri(uri)) PlaybackSessionManager.DLNA_PHOTOS else null
                val session = PlaybackSessions.begin(this, Source.DLNA, transport) {
                    dlnaRenderer.onPlayerStopped(mediaSession, releaseMedia = true)
                    upnpHttpServer.notifyAvTransportChanged()
                } ?: return@post
                intent.putExtra(PlaybackSessions.EXTRA_SESSION, session.id)
                startActivity(intent)
            }
        }

        dlnaRenderer.onPlay = {
            Timber.i("DLNA Play")
            // Send the play broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_PLAY).apply {
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onPause = {
            Timber.i("DLNA Pause")
            // Send the pause broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_PAUSE).apply {
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onStop = {
            Timber.i("DLNA Stop")
            // Send the stop broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_STOP).apply {
                setPackage(packageName)
            }
            // Gallery senders often send Stop immediately before the next URI.
            // The renderer already reports STOPPED. Defer only dismissing the photo.
            if (isImageUri(dlnaRenderer.getState().uri)) {
                val mediaSession = dlnaRenderer.getMediaSessionId()
                mainHandler.postDelayed({
                    if (!stopping && mediaSession == dlnaRenderer.getMediaSessionId() &&
                        dlnaRenderer.getState().transportState == DlnaMediaRenderer.TransportState.STOPPED) {
                        sendDlnaCommand(intent)
                    }
                }, 500L)
            } else {
                sendDlnaCommand(intent)
            }
        }

        dlnaRenderer.onSeek = { position ->
            Timber.i("DLNA Seek: $position")
            // Send the seek broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_SEEK).apply {
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_SEEK_POSITION, position)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onVolumeChanged = { volume ->
            Timber.i("DLNA Volume: $volume")
            // Send the volume broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_SET_VOLUME).apply {
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_VOLUME, volume)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onSpeedChanged = { speed ->
            Timber.i("DLNA Speed: $speed")
            // Send the playback speed broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_SET_SPEED).apply {
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_SPEED, speed)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        dlnaRenderer.onQualityUriChanged = { uri ->
            Timber.i("DLNA Quality URI: $uri")
            // Send the quality URI change broadcast to PlayerActivity
            val intent = Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_SET_QUALITY_URL).apply {
                putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_QUALITY_URI, uri)
                setPackage(packageName)
            }
            sendDlnaCommand(intent)
        }

        // Create the UPnP HTTP server
        upnpHttpServer = UpnpHttpServer(
            context = this,
            renderer = dlnaRenderer,
            deviceUuid = deviceUuid,
            deviceName = deviceInfoProvider.getDeviceName(),
            manufacturer = Build.MANUFACTURER,
            modelName = Build.MODEL,
            localIp = localIp,
            port = 8080
        )

        // Create the SSDP server
        ssdpServer = SsdpServer(
            context = this,
            deviceUuid = deviceUuid,
            localIp = localIp,
            httpPort = 8080
        )
    }

    private fun sendDlnaCommand(intent: Intent) {
        val mediaSession = dlnaRenderer.getMediaSessionId()
        mainHandler.post {
            val owner = PlaybackSessions.current(Source.DLNA) ?: return@post
            if (mediaSession != dlnaRenderer.getMediaSessionId()) return@post
            intent.putExtra(PlaybackSessions.EXTRA_SESSION, owner.id)
            intent.putExtra(com.cognizaunce.miracastreceiver.ui.PlayerActivity.EXTRA_SOURCE_TYPE, "DLNA")
            sendBroadcast(intent)
        }
    }

    private fun extractTitle(metadata: String): String {
        // Simple parsing of the title in DIDL-Lite metadata
        val titlePattern = Regex("<dc:title>(.*?)</dc:title>", RegexOption.IGNORE_CASE)
        val match = titlePattern.find(metadata)
        return match?.groupValues?.getOrNull(1) ?: getString(R.string.title_dlna)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAST) {
            PlaybackSessions.stop()
            // Stop the service as well as the player: audio can outlive its Surface/Activity.
            airPlayPlayerStarted = false
            sendBroadcast(Intent(com.cognizaunce.miracastreceiver.ui.PlayerActivity.ACTION_STOP).apply {
                setPackage(packageName)
            })
            stopSelf()
            return START_NOT_STICKY
        }
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) ?: false
        Timber.i("CastReceiverService started (fromBoot=$fromBoot)")

        startForegroundCompat(fromBoot)
        startMiracast()
        startWhenNetworkReady()

        return START_STICKY
    }

    /**
     * Foreground service type:
     * - a normal start from the UI uses mediaPlayback (cast playback);
     * - boot start must avoid mediaPlayback: Android 15+ throws
     *   ForegroundServiceStartNotAllowedException, so use connectedDevice
     *   (fits LAN casting; CHANGE_WIFI_STATE meets the requirement).
     */
    private fun startForegroundCompat(fromBoot: Boolean) {
        val type = if (fromBoot) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        // ServiceCompat ignores the type below API 29; safe on old TVs.
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), type)
    }

    /**
     * Start LAN receivers (AirPlay/DLNA/Google Cast) once there is a LAN IP.
     * Miracast starts separately, without waiting.
     *
     * At boot Wi-Fi is often still connecting; SSDP/mDNS would bind the wrong address
     * and phones would find nothing. Check every 5s until ready or stopped.
     */
    private fun startWhenNetworkReady() {
        if (stopping) return
        networkWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        networkWaitRunnable = null

        // onStartCommand while running (e.g. after Wi-Fi Direct permission):
        // startMiracast already retried. Re-init would add a second AirPlay/DLNA set
        // that cannot bind port 7000 while the old one keeps accepting, so video events
        // reach the dead set and iPhone gets no playback state.
        if (servicesStarted) {
            return
        }

        if (NetworkUtils.getLocalIpAddress(this) != null) {
            initReceivers()
            startLanServices()
            return
        }

        Timber.i("Network not ready yet, retry in ${NETWORK_RETRY_INTERVAL_MS}ms")
        ReceiverStatus.service = ReceiverStatus.Service.WAITING_NETWORK
        val runnable = Runnable {
            startWhenNetworkReady()
        }
        networkWaitRunnable = runnable
        mainHandler.postDelayed(runnable, NETWORK_RETRY_INTERVAL_MS)
    }

    private fun startLanServices() {
        servicesStarted = true
        // Start the AirPlay 2 receiver
        airPlayReceiver.start()
        // Surface recreated: restore AirPlay URL video and mirroring output
        com.cognizaunce.miracastreceiver.ui.PlayerActivity.mirrorSurfaceListener = { airPlayReceiver.onVideoSurfaceChanged() }
        com.cognizaunce.miracastreceiver.ui.PlayerActivity.airPlayKeyHandler = airPlayReceiver::onRemoteKey

        // Start the DLNA/UPnP services
        upnpHttpServer.start()
        ssdpServer.start()
        googleCastReceiver.start()
        ReceiverStatus.service = ReceiverStatus.Service.RUNNING

        Timber.i("LAN cast services started (AirPlay + DLNA + experimental Google Cast)")
    }

    /** Wi-Fi Direct needs no router or LAN IP. */
    private fun startMiracast() {
        if (stopping) return
        if (miracastStarted) {
            // Restarted after permission: retry discovery only, keep the WFD receiver.
            runCatching { wifiDirectManager.start() }
            return
        }
        initWfdServer()
        miracastStarted = true
        wfdServer.start()

        // Set the P2P device name before createGroup so the group SSID/probe
        // responses use the app's display name instead of Android_XXXX.
        // Inject after onGroupCreated: createGroup is asynchronous and can overwrite WFD IE.
        val appContext = applicationContext
        wfdRootExecutor.execute {
            runCatching {
                WfdRootHelper.setDeviceName(appContext, DeviceInfoProvider(appContext).getDeviceName())
            }
            mainHandler.post { if (!stopping) wifiDirectManager.start() }
        }
        mainHandler.postDelayed({
            if (!stopping && ReceiverStatus.miracast == ReceiverStatus.Miracast.CHECKING) {
                ReceiverStatus.miracast = ReceiverStatus.Miracast.SETUP_FAILED
            }
        }, 30_000L)
        Timber.i("Miracast/WFD started independently of LAN readiness")
        if (BuildConfig.DEBUG) {
            runCatching {
                Timber.i("EDID check: %s", com.cognizaunce.miracastreceiver.miracast.WfdDisplayEdid.toM3Value(this))
            }.onFailure { Timber.w(it, "EDID check failed") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun advertiseMiracast() {
        if (stopping) return
        if (wifiDirectManager.isWfdConfigured) {
            ReceiverStatus.miracast = ReceiverStatus.Miracast.ADVERTISING
            return
        }
        // This setting alone does not prove Sink capability. Report it as unverified,
        // and allow systems with their own WFD advertising to work without root.
        val systemEnabled = runCatching {
            android.provider.Settings.Global.getInt(contentResolver, "wifi_display_on", 0) == 1
        }.getOrDefault(false)
        // wifi_display_on is commonly a source-mode setting; it does not prove
        // that a sink IE exists. Always attempt the same idempotent injection,
        // including on rooted ROMs without a vendor system executor (#53).
        if (rootAdvertisingPending) return
        rootAdvertisingPending = true
        rootAdvertisingAttempted = true
        ReceiverStatus.miracast = ReceiverStatus.Miracast.CHECKING
        val appContext = applicationContext
        wfdRootExecutor.execute {
            val result = runCatching { WfdRootHelper.advertiseSinkResult(appContext) }
                .getOrDefault(WfdRootHelper.AdvertiseResult.COMMAND_FAILED)
            mainHandler.post {
                rootAdvertisingPending = false
                if (!stopping) {
                    rootAdvertisingActive = result == WfdRootHelper.AdvertiseResult.COMMAND_SENT
                    syncRootDeviceName()
                    ReceiverStatus.miracast = p2pFailure ?: when {
                        // This attempt's result wins; a stale app-side flag cannot
                        // report ADVERTISING after a failed framework attempt.
                        result == WfdRootHelper.AdvertiseResult.COMMAND_SENT ->
                            ReceiverStatus.Miracast.ADVERTISING
                        result == WfdRootHelper.AdvertiseResult.ROOT_UNAVAILABLE &&
                            wifiDirectManager.isWfdConfigured ->
                            ReceiverStatus.Miracast.ADVERTISING
                        result == WfdRootHelper.AdvertiseResult.ROOT_UNAVAILABLE && systemEnabled ->
                            ReceiverStatus.Miracast.SYSTEM_MANAGED
                        result == WfdRootHelper.AdvertiseResult.ROOT_UNAVAILABLE ->
                            ReceiverStatus.Miracast.ROOT_REQUIRED
                        else -> ReceiverStatus.Miracast.SETUP_FAILED
                    }
                    Timber.i("Miracast startup: %s (%s)", ReceiverStatus.miracast, result)
                }
            }
        }
    }

    private fun syncRootDeviceName() {
        if (!rootAdvertisingActive || stopping) return
        val appContext = applicationContext
        wfdRootExecutor.execute {
            if (!stopping) {
                val name = DeviceInfoProvider(appContext).getDeviceName()
                if (!WfdRootHelper.setDeviceName(appContext, name)) {
                    Timber.w("WFD: could not sync P2P device name")
                }
            }
        }
    }

    /** Swiped from recents: disconnect too, or the sender thinks it is still casting. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Android can prune an older player task while a newer one is on screen.
        val tasks = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        if (runCatching { tasks.appTasks.any {
                it.taskInfo.topActivity?.className == com.cognizaunce.miracastreceiver.ui.PlayerActivity::class.java.name
            } }.getOrDefault(false)) {
            Timber.i("Ignoring removed task while a player task is still active")
            return
        }
        Timber.i("Task removed, tearing down cast sessions")
        if (miracastStarted) shutdownMiracast()
        super.onTaskRemoved(rootIntent)
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        PlaybackSessions.stop()
        AppSettings.unobserve(this, nameListener)
        ReceiverStatus.service = ReceiverStatus.Service.STOPPED
        super.onDestroy()
        Timber.i("CastReceiverService destroyed")

        networkWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        networkWaitRunnable = null

        // Even while waiting for LAN, release WFD/P2P and the broadcast receiver.
        if (miracastStarted) shutdownMiracast()

        try {
            unregisterReceiver(playerStateReceiver)
        } catch (e: Exception) {
            Timber.e(e, "Error unregistering playerStateReceiver")
        }

        // The LAN receivers may not be initialized yet.
        if (!initialized) return

        // Stop the AirPlay 2 receiver
        com.cognizaunce.miracastreceiver.ui.PlayerActivity.mirrorSurfaceListener = null
        com.cognizaunce.miracastreceiver.ui.PlayerActivity.airPlayKeyHandler = null
        airPlayReceiver.stop()

        // Stop the DLNA/UPnP services
        ssdpServer.stop()
        upnpHttpServer.stop()
        googleCastReceiver.stop()
        castPlayerBridge.stop()
    }

    /**
     * Disconnect Miracast and stop advertising.
     *
     * WFD IE and P2P group live in wpa_supplicant and **outlive the app**.
     * If not removed, Windows still finds this device after the app closes.
     */
    private fun shutdownMiracast() {
        stopping = true
        miracastStarted = false
        rootAdvertisingActive = false
        runCatching { wfdServer.stop() }
        if (rootAdvertisingAttempted) {
            rootAdvertisingAttempted = false
            val appContext = applicationContext
            wfdRootExecutor.execute { runCatching { WfdRootHelper.stopAdvertising(appContext) } }
        }
        runCatching { wifiDirectManager.stop() }
    }

    private fun generateDeviceUuid(): String {
        // Generate a stable UUID from the device info
        val deviceId = "${Build.MANUFACTURER}-${Build.MODEL}-${Build.SERIAL}"
        return UUID.nameUUIDFromBytes(deviceId.toByteArray()).toString()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                // Recreating a channel only updates its name/description, so restarts apply a new language
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, com.cognizaunce.miracastreceiver.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopCast = PendingIntent.getService(
            this, 1, Intent(this, CastReceiverService::class.java).setAction(ACTION_STOP_CAST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_waiting))
            .setSmallIcon(R.drawable.ic_stat_miracast)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.notification_stop_cast), stopCast)
            .build()
    }
}
