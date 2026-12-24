package com.cognizaunce.miracastreceiver.utils

import android.content.Context
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import timber.log.Timber
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Network helpers
 */
object NetworkUtils {

    /**
     * Checks whether the network is connected.
     *
     * `activeNetwork` / `getNetworkCapabilities` are API 23+, minSdk is 21:
     * NoSuchMethodError on Android 5.x, and at startup,
     * so it crashed on launch. Older versions use the deprecated activeNetworkInfo.
     */
    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        @Suppress("DEPRECATION")
        return cm.activeNetworkInfo?.isConnected == true
    }

    /**
     * Wi-Fi connected. Same fallback, see [isNetworkAvailable].
     */
    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val capabilities = cm.getNetworkCapabilities(network) ?: return false
            return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        @Suppress("DEPRECATION")
        return cm.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI
    }

    /**
     * This device's LAN IPv4.
     *
     * Prefers the default network's LinkProperties:
     * the address phones can reach.
     *
     * Taking the first non-loopback IPv4 from NetworkInterface follows kernel order,
     * and on TVs p2p0 (Wi-Fi Direct, 192.168.49.x or 192.168.x.x)
     * often precedes wlan0. The UI and mDNS TXT then gave a p2p address
     * nobody could connect to. DeviceInfoProvider and DLNA
     * use this too, so it also got into AirPlay / DLNA announcements.
     *
     * @param context uses the default network first; null = interfaces only (old callers).
     */
    fun getLocalIpAddress(context: Context? = null): String? {
        if (context != null) {
            getDefaultNetworkIpv4(context)?.let { return it }
        }

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!isRealNetworkInterface(networkInterface)) continue

                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()

                    // IPv4 only, no loopback
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        val ip = address.hostAddress
                        Timber.d("Found IP address: $ip (${networkInterface.name})")
                        return ip
                    }
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Error getting local IP address")
        }
        return null
    }

    /** IPv4 of the default network. activeNetwork is API 23+. */
    private fun getDefaultNetworkIpv4(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null

        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork ?: return null
            val linkProperties = cm.getLinkProperties(network) ?: return null

            val ip = linkProperties.linkAddresses
                .map { it.address }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress

            ip?.let { Timber.d("Found IP address: $it (default network)") }
            ip
        } catch (e: Exception) {
            Timber.w(e, "Error reading address of the default network")
            null
        }
    }

    /**
     * Real network interface.
     *
     * Skips p2p (Wi-Fi Direct), dummy, tun/tap (VPN), rmnet (cellular):
     * they have IPv4 too, but phones cannot use it.
     */
    private fun isRealNetworkInterface(networkInterface: NetworkInterface): Boolean {
        if (networkInterface.isLoopback) return false
        if (!networkInterface.isUp) return false

        val name = networkInterface.name.lowercase()
        return VIRTUAL_INTERFACE_PREFIXES.none { name.startsWith(it) }
    }

    /** Virtual interface prefixes, see [isRealNetworkInterface]. */
    private val VIRTUAL_INTERFACE_PREFIXES = listOf(
        "p2p", "dummy", "tun", "tap", "rmnet", "ppp", "sit", "ip6tnl", "ipsec", "clat"
    )

    /**
     * Returns the Wi-Fi SSID
     */
    fun getWifiSSID(context: Context): String? {
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wifiInfo = wifiManager.connectionInfo
            return wifiInfo.ssid?.replace("\"", "")
        } catch (e: Exception) {
            Timber.e(e, "Error getting WiFi SSID")
        }
        return null
    }

    /**
     * Returns the device's MAC address (for AirPlay)
     */
    fun getMacAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()

                // Skip loopback interfaces
                if (networkInterface.isLoopback) continue

                // Get the hardware address
                val mac = networkInterface.hardwareAddress
                if (mac != null && mac.isNotEmpty()) {
                    val macAddress = mac.joinToString(":") {
                        String.format("%02X", it)
                    }
                    Timber.d("Found MAC address: $macAddress")
                    return macAddress
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Error getting MAC address")
        }

        // Fall back to a random MAC address
        return generateRandomMacAddress()
    }

    /**
     * Generates a random MAC address
     */
    private fun generateRandomMacAddress(): String {
        val mac = ByteArray(6) { (0..255).random().toByte() }
        // Set the locally administered bit
        mac[0] = (mac[0].toInt() or 0x02).toByte()
        return mac.joinToString(":") { String.format("%02X", it) }
    }
}
