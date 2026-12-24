package com.cognizaunce.miracastreceiver.miracast

import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import android.util.Log

/**
 * Runs as uid 1000(system), started by the vendor's executor via app_process.
 *
 * Why: `WifiP2pManager.setWFDInfo()` needs the signature permission
 * `CONFIGURE_WIFI_DISPLAY`. Apps cannot get it, but `android.uid.system`
 * (uid 1000, shared by this ROM's com.jmgo.systemapi) has it
 * (`dumpsys package com.jmgo.systemapi`: granted=true). So a uid 1000
 * process can use the framework API without root or the supplicant socket.
 *
 * Started with (built by WfdRootHelper):
 *   app_process -Djava.class.path=<base.apk> /system/bin \
 *       com.cognizaunce.miracastreceiver.miracast.WfdSystemMain <controlPort>
 */
object WfdSystemMain {
    private const val TAG = "WfdSystem"
    private const val RESULT_PROP = "debug.jmgo.wfd.framework"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "list") {
            listApi()
            System.exit(0)
            return
        }
        if (args.firstOrNull() == "name") {
            setDeviceName(args)
            return
        }
        val port = args.getOrNull(0)?.toIntOrNull() ?: 7236
        val token = args.getOrNull(1).orEmpty()
        val disable = args.getOrNull(2) == "disable"
        // One property per run, so a stale value from an earlier run can never be
        // mistaken for this run's result.
        val resultProp = if (token.isNotEmpty()) "$RESULT_PROP.$token" else RESULT_PROP
        try {
            runCatching { Looper.prepareMainLooper() }

            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val ctx = at.getMethod("getSystemContext").invoke(thread) as Context

            val mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            val callbackThread = android.os.HandlerThread("wfd-cb").apply { start() }
            val channel = mgr.initialize(ctx, callbackThread.looper, null)

            val wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val info = wfdCls.getDeclaredConstructor().newInstance()
            val enabled = !disable
            // This ROM: setEnabled/isEnabled; AOSP: setWfdEnabled. Try both.
            if (!invokeIfPresent(wfdCls, info, "setEnabled", Boolean::class.javaPrimitiveType, enabled)) {
                invokeIfPresent(wfdCls, info, "setWfdEnabled", Boolean::class.javaPrimitiveType, enabled)
            }
            val primarySink = runCatching { wfdCls.getField("DEVICE_TYPE_PRIMARY_SINK").getInt(null) }
                .getOrDefault(1)
            invokeIfPresent(wfdCls, info, "setDeviceType", Int::class.javaPrimitiveType, primarySink)
            invokeIfPresent(wfdCls, info, "setSessionAvailable", Boolean::class.javaPrimitiveType, enabled)
            invokeIfPresent(wfdCls, info, "setControlPort", Int::class.javaPrimitiveType, port)
            invokeIfPresent(wfdCls, info, "setMaxThroughput", Int::class.javaPrimitiveType, 50)
            if (enabled) setUibcBit(wfdCls, info)

            // setWFDInfo or setWfdInfo, depending on the ROM. Try both.
            val signature = arrayOf(
                WifiP2pManager.Channel::class.java,
                wfdCls,
                WifiP2pManager.ActionListener::class.java
            )
            val method = runCatching { WifiP2pManager::class.java.getMethod("setWFDInfo", *signature) }
                .getOrElse { WifiP2pManager::class.java.getMethod("setWfdInfo", *signature) }

            // Report the actual asynchronous result, never a fixed sleep.
            val latch = java.util.concurrent.CountDownLatch(1)
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    setProp(resultProp, "success")
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    setProp(resultProp, "failure:$reason")
                    latch.countDown()
                }
            }
            method.invoke(mgr, channel, info, listener)
            // Callback is delivered on the HandlerThread looper; the helper process can
            // exit as soon as the result is known (or after the timeout).
            val done = latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) setProp(resultProp, "timeout")

            if (disable) {
                // Clearing the WFD info alone leaves the P2P group's probe responses
                // advertising the sink; mirror WifiDirectManager.stop().
                val cleanup = java.util.concurrent.CountDownLatch(2)
                val cleanupListener = object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        cleanup.countDown()
                    }

                    override fun onFailure(reason: Int) {
                        cleanup.countDown()
                    }
                }
                runCatching { mgr.clearLocalServices(channel, cleanupListener) }
                runCatching { mgr.removeGroup(channel, cleanupListener) }
                cleanup.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            runCatching { callbackThread.quitSafely() }
        } catch (t: Throwable) {
            setProp(resultProp, "error:${t.javaClass.simpleName}")
            Log.e(TAG, "failed: $t", t)
        } finally {
            System.exit(0)
        }
    }

    /** UIBC support is WFD device-info bit 8; Android 16 exposes no public setter. */
    private fun setUibcBit(wfdCls: Class<*>, info: Any) {
        runCatching {
            val field = wfdCls.getDeclaredField("mDeviceInfo")
            field.isAccessible = true
            field.setInt(info, field.getInt(info) or 0x100)
            Log.i(TAG, "deviceInfo=0x${Integer.toHexString(field.getInt(info))}")
        }.onFailure { Log.w(TAG, "UIBC bit not set: ${it.message}") }
    }

    /**
     * Set the Wi-Fi Direct device name as uid 1000. Windows shows this name in
     * the wireless display list instead of the supplicant's Android_XXXX default.
     */
    private fun setDeviceName(args: Array<String>) {
        val token = args.getOrNull(1).orEmpty()
        val encoded = args.getOrNull(2).orEmpty()
        val resultProp = if (token.isNotEmpty()) "$RESULT_PROP.$token" else RESULT_PROP
        try {
            runCatching { Looper.prepareMainLooper() }

            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            val ctx = at.getMethod("getSystemContext").invoke(thread) as Context

            val mgr = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
            val callbackThread = android.os.HandlerThread("wfd-name").apply { start() }
            val channel = mgr.initialize(ctx, callbackThread.looper, null)
            val name = decodeName(encoded) ?: throw IllegalArgumentException("bad name")
            val latch = java.util.concurrent.CountDownLatch(1)
            val listener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    setProp(resultProp, "success")
                    Log.i(TAG, "device name set: $name")
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    setProp(resultProp, "failure:$reason")
                    Log.w(TAG, "device name failed: $reason")
                    latch.countDown()
                }
            }
            WifiP2pManager::class.java.getMethod(
                "setDeviceName",
                WifiP2pManager.Channel::class.java,
                String::class.java,
                WifiP2pManager.ActionListener::class.java
            ).invoke(mgr, channel, name, listener)
            val done = latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) setProp(resultProp, "timeout")
            runCatching { callbackThread.quitSafely() }
        } catch (t: Throwable) {
            setProp(resultProp, "error:${t.javaClass.simpleName}")
            Log.e(TAG, "set name failed: $t", t)
        } finally {
            System.exit(0)
        }
    }

    private fun decodeName(encoded: String): String? = runCatching {
        val bytes = android.util.Base64.decode(
            encoded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
        String(bytes, Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun listApi() {
        runCatching {
            val wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            wfdCls.declaredConstructors.forEach { c ->
                Log.i(TAG, "ctor(${c.parameterTypes.joinToString { it.simpleName }})")
            }
            wfdCls.declaredFields.forEach { f ->
                Log.i(TAG, "field ${f.name}: ${f.type.simpleName}")
            }
            wfdCls.declaredMethods.sortedBy { it.name }.forEach { m ->
                Log.i(TAG, "method ${m.name}(${m.parameterTypes.joinToString { it.simpleName }})")
            }
        }
    }

    private fun invokeIfPresent(cls: Class<*>, target: Any, name: String, type: Class<*>?, value: Any): Boolean =
        runCatching { cls.getMethod(name, type).invoke(target, value); true }
            .onFailure { Log.w(TAG, "skip $name: ${it.message}") }
            .getOrDefault(false)

    private fun setProp(key: String, value: String) {
        runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("set", String::class.java, String::class.java).invoke(null, key, value)
        }
    }
}
