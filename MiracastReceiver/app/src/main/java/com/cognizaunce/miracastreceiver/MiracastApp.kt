package com.cognizaunce.miracastreceiver

import android.app.Application
import com.cognizaunce.miracastreceiver.util.AppLanguage
import timber.log.Timber

/**
 * Miracast Receiver Application
 */
class MiracastApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Set up Timber logging
        if (BuildConfig.DEBUG) {
            Timber.plant(object : Timber.DebugTree() {
                override fun isLoggable(tag: String?, priority: Int): Boolean =
                    priority >= android.util.Log.INFO
            })
        }

        // Restore the UI language before any activity or service is created
        AppLanguage.restore(this)

        Timber.i("MiracastApp initialized")
    }
}
