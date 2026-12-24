package com.cognizaunce.miracastreceiver.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.cognizaunce.miracastreceiver.service.CastReceiverService
import com.cognizaunce.miracastreceiver.util.AppSettings
import timber.log.Timber

/**
 * Start on boot: starts the cast service without the UI.
 *
 * Network may not be ready; the service polls for a LAN IP before
 * AirPlay/DLNA. Miracast uses Wi-Fi Direct and starts at once.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            // Fast boot on some TVs/boxes skips the standard BOOT_COMPLETED
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            // Updates kill the process; restore the service
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return

        if (!AppSettings.isAutoStartOnBoot(context)) {
            Timber.i("Boot received ($action) but auto-start is disabled")
            return
        }

        val serviceIntent = Intent(context, CastReceiverService::class.java).apply {
            putExtra(CastReceiverService.EXTRA_FROM_BOOT, true)
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
            Timber.i("Boot received ($action), cast receiver service starting")
        } catch (e: Exception) {
            // Android 12+ limits background service starts; non-boot broadcasts like
            // MY_PACKAGE_REPLACED may be refused. Do not crash.
            Timber.e(e, "Failed to start cast service from $action")
        }
    }
}
