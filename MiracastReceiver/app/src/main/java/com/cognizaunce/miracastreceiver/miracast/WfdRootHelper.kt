package com.cognizaunce.miracastreceiver.miracast

import android.content.Context
import timber.log.Timber
import java.io.File
/**
 * Injects the WFD IE for a Wi-Fi Display sink into wpa_supplicant via root.
 *
 * Why root: Windows finds wireless displays by the WFD IE in beacons/probe responses,
 * but `WifiP2pManager.setWFDInfo()` needs the signature permission `CONFIGURE_WIFI_DISPLAY`
 * and fails for apps (`SecurityException: Wifi Display Permission denied`).
 * Only way around: wpa_supplicant's control socket, which needs root and the right
 * SELinux context, so su runs the bundled [BINARY_NAME] (see cpp/wfdctl.c).
 *
 * Without root everything returns false: no Miracast discovery, other methods unaffected.
 */
object WfdRootHelper {
    enum class AdvertiseResult { COMMAND_SENT, ROOT_UNAVAILABLE, HELPER_MISSING, SOCKET_UNAVAILABLE, COMMAND_FAILED }

    private const val BINARY_NAME = "libwfdctl.so"

    /** Token of the successful framework advertisement, used for symmetric stop. */
    @Volatile private var lastFrameworkToken: String? = null
    @Volatile private var lastFrameworkPort: Int = 7236

    /** Common control socket paths, newest first. */
    private val CTRL_SOCKET_PATHS = listOf(
        "/data/vendor/wifi/wpa/sockets/p2p-dev-wlan0",
        "/data/misc/wifi/sockets/p2p-dev-wlan0",
        "/data/vendor/wifi/wpa/sockets/p2p0",
        "/data/misc/wifi/sockets/p2p0",
        "/data/vendor/wifi/wpa/sockets/wlan0",
        "/data/misc/wifi/sockets/wlan0"
    )

    /**
     * WFD device info subelement (0), 6 bytes:
     *   0011 → primary sink(01) + session available(bits4-5=01)
     *   1c44 → RTSP control port 7236
     *   0032 → max throughput 50 Mbps
     * The leading 0006 is the length, required by wpa_supplicant.
     */
    private fun subelemHex(controlPort: Int, maxThroughputMbps: Int = 50): String =
        "0006" + "0011" +
            "%04x".format(controlPort) + "%04x".format(maxThroughputMbps)

    /**
     * Inject the WFD IE so this device is found as a Miracast sink.
     *
     * @param controlPort RTSP port in the IE (WFD standard 7236)
     * @return command ran (discovery also depends on driver sink support)
     */
    fun advertiseSink(context: Context, controlPort: Int = 7236): Boolean =
        advertiseSinkResult(context, controlPort) == AdvertiseResult.COMMAND_SENT

    fun advertiseSinkResult(context: Context, controlPort: Int = 7236): AdvertiseResult {
        if (!isRootAvailable()) {
            // No su on this device. Some vendor ROMs ship a system-uid executor; use it
            // to run the framework API without widening any system path permissions.
            if (!isSystemExecutorAvailable(context)) return AdvertiseResult.ROOT_UNAVAILABLE
            return if (advertiseViaSystemExecutor(context, controlPort)) {
                AdvertiseResult.COMMAND_SENT
            } else {
                // A failed/timed-out framework call must not surface as ROOT_UNAVAILABLE.
                AdvertiseResult.COMMAND_FAILED
            }
        }
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.exists()) {
            Timber.w("WFD: $BINARY_NAME not found in nativeLibraryDir")
            return AdvertiseResult.HELPER_MISSING
        }

        val socketPath = CTRL_SOCKET_PATHS.firstOrNull { runAsRoot("ls $it") }
        if (socketPath == null) {
            Timber.w("WFD: no accessible wpa_supplicant control socket found")
            return AdvertiseResult.SOCKET_UNAVAILABLE
        }

        val cmd = "${binary.absolutePath} $socketPath " +
            "\"SET wifi_display 1\" " +
            "\"ENSURE_SINK ${subelemHex(controlPort)}\""

        return if (runAsRoot(cmd)) {
            Timber.i("WFD: sink IE injected via $socketPath (control port $controlPort)")
            AdvertiseResult.COMMAND_SENT
        } else {
            Timber.w("WFD: sink IE command failed or timed out after root authorization")
            AdvertiseResult.COMMAND_FAILED
        }
    }

    /**
     * Rootless: run [WfdSystemMain] through the vendor's system (uid 1000) executor.
     *
     * Framework path only: ActionListener gives the real result, and no permissions on
     * /data/vendor or the supplicant socket are loosened. False if unavailable;
     * no more 777/666 on system paths.
     */
    fun advertiseViaSystemExecutor(context: Context, controlPort: Int = 7236): Boolean =
        advertiseViaFramework(context, controlPort)

    /**
     * Run [WfdSystemMain] as uid 1000 (app_process), calling the framework's
     * `WifiP2pManager.setWFDInfo()`.
     *
     * Each run has its own token; the helper writes its ActionListener result to
     * `debug.jmgo.wfd.framework.<token>`, so old results are never read.
     */
    fun advertiseViaFramework(context: Context, controlPort: Int = 7236): Boolean {
        val apk = context.applicationInfo?.sourceDir ?: return false
        val token = System.nanoTime().toString()
        val resultProp = "debug.jmgo.wfd.framework.$token"
        val cmd = "/system/bin/app_process -Djava.class.path=$apk /system/bin " +
            "com.cognizaunce.miracastreceiver.miracast.WfdSystemMain $controlPort $token"
        SystemExecClient.exec(context, cmd, 25_000)
        val value = readSystemProperty(resultProp)
        val ok = value == "success"
        if (ok) {
            lastFrameworkToken = token
            lastFrameworkPort = controlPort
        }
        Timber.i("WFD: framework setWFDInfo %s (result=%s)", if (ok) "ok" else "failed", value)
        return ok
    }

    private fun readSystemProperty(key: String): String? = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        sp.getMethod("get", String::class.java).invoke(null, key) as? String
    }.getOrNull()

    /** Firmware has a system executor (com.jmgo.systemapi). */
    fun isSystemExecutorAvailable(context: Context): Boolean = SystemExecClient.isInstalled(context)

    /** Rename the native P2P device while WFD is advertised. */
    fun setDeviceName(context: Context, displayName: String): Boolean {
        val name = P2pDeviceName.fromDisplayName(displayName) ?: return false
        val frameworkOk = setDeviceNameViaFramework(context, name)
        if (frameworkOk) return true
        if (!isRootAvailable()) return false
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.exists()) return false
        val socket = CTRL_SOCKET_PATHS.firstOrNull { runAsRoot("ls $it") } ?: return false
        val command = P2pDeviceName.command(binary.absolutePath, socket, name) ?: return false
        if (!runAsRoot(command)) return false
        // Keep Android's stored P2P name in sync, so framework reinitialization keeps it.
        if (!runAsRoot("settings put global wifi_p2p_device_name ${P2pDeviceName.quote(name)}")) {
            Timber.w("WFD: P2P name sent, but system name persistence failed")
        }
        Timber.i("WFD: P2P device name command sent")
        return true
    }

    /**
     * No-root path: run [WfdSystemMain] as uid 1000 to call
     * `WifiP2pManager.setDeviceName()`. The name is base64-packed so spaces and
     * non-ASCII characters survive the vendor executor's argument splitting.
     */
    private fun setDeviceNameViaFramework(context: Context, name: String): Boolean {
        if (!isSystemExecutorAvailable(context)) return false
        val apk = context.applicationInfo?.sourceDir ?: return false
        val encoded = android.util.Base64.encodeToString(
            name.toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
        val token = System.nanoTime().toString()
        val resultProp = "debug.jmgo.wfd.framework.$token"
        val cmd = "/system/bin/app_process -Djava.class.path=$apk /system/bin " +
            "com.cognizaunce.miracastreceiver.miracast.WfdSystemMain name $token $encoded"
        SystemExecClient.exec(context, cmd, 20_000)
        val value = readSystemProperty(resultProp)
        val ok = value == "success"
        Timber.i("WFD: framework setDeviceName %s (result=%s)", if (ok) "ok" else "failed", value)
        return ok
    }

    /** Stop WFD advertising (receiver stopped / app exit), same path as start. */
    fun stopAdvertising(context: Context): Boolean {
        val advertised = lastFrameworkToken
        // Also run a best-effort framework disable when the advertisement may have been
        // left behind by a previous process (app killed while enabling) or a restart.
        if (advertised != null || isSystemExecutorAvailable(context)) {
            val apk = context.applicationInfo?.sourceDir ?: return false
            val token = System.nanoTime().toString()
            val resultProp = "debug.jmgo.wfd.framework.$token"
            val cmd = "/system/bin/app_process -Djava.class.path=$apk /system/bin " +
                "com.cognizaunce.miracastreceiver.miracast.WfdSystemMain $lastFrameworkPort $token disable"
            SystemExecClient.exec(context, cmd, 25_000)
            val value = readSystemProperty(resultProp)
            val ok = value == "success"
            if (ok) lastFrameworkToken = null
            Timber.i("WFD: framework stop %s (result=%s)", if (ok) "ok" else "failed", value)
            if (ok || advertised != null) return ok
        }
        // Root fallback for devices that advertised through the su helper.
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.exists()) return false
        val socketPath = CTRL_SOCKET_PATHS.firstOrNull { runAsRoot("ls $it") } ?: return false
        return runAsRoot("${binary.absolutePath} $socketPath \"SET wifi_display 0\"")
    }

    /** Root available (UI hint for Miracast). */
    fun isRootAvailable(): Boolean = runAsRoot("test \"$(id -u)\" = 0")

    private fun runAsRoot(command: String): Boolean = try {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        waitForRootCommand(process)
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        Timber.d("WFD root unavailable: ${e.message}")
        false
    }
}
