package com.weekd.miracastreceiver.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat

fun registerNotExportedReceiver(
    context: Context,
    receiver: BroadcastReceiver,
    intentFilter: IntentFilter
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.registerReceiver(
            context,
            receiver,
            intentFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    } else {
        context.registerReceiver(receiver, intentFilter)
    }
}