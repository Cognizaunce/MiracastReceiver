package com.cognizaunce.miracastreceiver.miracast

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rootless fallback: com.jmgo.systemapi.SettingService in JMGO firmware
 * runs shell commands as uid 1000(system).
 *
 * Protocol from the com.exec.cmd source (direct Binder, APK not needed):
 *   ComponentName("com.jmgo.systemapi", "com.jmgo.systemapi.SettingService")
 *   writeInterfaceToken("com.jmgo.systemapi.ISettings")
 *   writeString(command)
 *   transact(10, ...) -> String
 *
 * execCommand always returns null (tested), so "transact did not throw"
 * only means accepted; the caller checks the effect.
 */
object SystemExecClient {
    private const val SERVICE_PKG = "com.jmgo.systemapi"
    private const val SERVICE_CLS = "com.jmgo.systemapi.SettingService"
    private const val INTERFACE = "com.jmgo.systemapi.ISettings"
    private const val TRANSACTION_EXEC = 10

    private val main = Handler(Looper.getMainLooper())

    /** Firmware has this executor. */
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SERVICE_PKG, 0)
        true
    }.getOrDefault(false)

    /**
     * Run a command as uid 1000; returns accepted, not succeeded.
     */
    fun exec(context: Context, command: String, timeoutMs: Long = 40_000): Boolean {
        Timber.i("SystemExec: exec(%d chars) ...", command.length)
        val done = CountDownLatch(1)
        val accepted = AtomicBoolean(false)
        val unbound = AtomicBoolean(false)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                Timber.i("SystemExec: connected, binder=%s", binder != null)
                // transact blocks until done; keep off the main thread.
                Thread {
                    try {
                        if (binder != null) accepted.set(transact(binder, command))
                    } catch (e: Exception) {
                        Timber.w(e, "SystemExec transact failed")
                    } finally {
                        done.countDown()
                        if (unbound.compareAndSet(false, true)) {
                            main.post { runCatching { context.unbindService(this) } }
                        }
                    }
                }.start()
            }

            override fun onServiceDisconnected(name: ComponentName?) { }
        }

        var bound = false
        return try {
            val intent = Intent().setComponent(ComponentName(SERVICE_PKG, SERVICE_CLS))
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            if (!bound) {
                Timber.w("SystemExec: bindService returned false")
                return false
            }
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Timber.w("SystemExec: timeout after %d ms", timeoutMs)
                if (unbound.compareAndSet(false, true)) {
                    runCatching { context.unbindService(conn) }
                }
                return false
            }
            accepted.get()
        } catch (e: Exception) {
            Timber.w(e, "SystemExec bind failed")
            if (bound && unbound.compareAndSet(false, true)) {
                runCatching { context.unbindService(conn) }
            }
            false
        }
    }

    private fun transact(binder: IBinder, command: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(INTERFACE)
            data.writeString(command)
            binder.transact(TRANSACTION_EXEC, data, reply, 0)
        } catch (e: Exception) {
            Timber.w(e, "SystemExec transact exception")
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
