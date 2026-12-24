package com.cognizaunce.miracastreceiver.util

import android.content.Context

/**
 * App settings (main screen switches).
 *
 * Separate from internal prefs (AirPlay pairing, device UUID),
 * so clearing pairings keeps user settings.
 */
object AppSettings {
    const val KEY_RECEIVER_NAME = "receiver_name"
    const val KEY_AIRPLAY_PORTRAIT_DISPLAY = "airplay_portrait_display"

    fun getMiracastManualRotation(context: Context): Int = prefs(context).getInt("miracast_manual_rotation", 0)
    fun isMiracastPortraitDisplay(context: Context): Boolean = prefs(context).getBoolean("miracast_portrait_display", false)

    fun setMiracastRotation(context: Context, manual: Int, effective: Int): Boolean {
        val portrait = effective % 180 != 0
        val changed = isMiracastPortraitDisplay(context) != portrait
        if (changed || getMiracastManualRotation(context) != manual) {
            prefs(context).edit().putInt("miracast_manual_rotation", manual)
                .putBoolean("miracast_portrait_display", portrait).apply()
        }
        return changed
    }

    fun isAirPlayPortraitDisplay(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AIRPLAY_PORTRAIT_DISPLAY, false)

    fun getAirPlayManualRotation(context: Context): Int =
        prefs(context).getInt("airplay_manual_rotation", 0)

    /** Returns true when the declaration changes orientation and requires sender renegotiation. */
    fun setAirPlayRotation(context: Context, manual: Int, effective: Int): Boolean {
        val portrait = effective % 180 != 0
        val changed = isAirPlayPortraitDisplay(context) != portrait
        if (changed || getAirPlayManualRotation(context) != manual) {
            prefs(context).edit().putBoolean(KEY_AIRPLAY_PORTRAIT_DISPLAY, portrait)
                .putInt("airplay_manual_rotation", manual).apply()
        }
        return changed
    }

    fun getReceiverName(context: Context): String =
        prefs(context).getString(KEY_RECEIVER_NAME, "") ?: ""

    /** Empty means follow the system name. All entry points share the same validation. */
    fun setReceiverName(context: Context, value: String): Boolean {
        val name = if (value.isEmpty()) "" else ReceiverName.normalize(value) ?: return false
        return prefs(context).edit().putString(KEY_RECEIVER_NAME, name).commit()
    }

    fun observe(context: Context, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).registerOnSharedPreferenceChangeListener(listener)

    fun unobserve(context: Context, listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    fun isAutoRotateToFit(context: Context): Boolean = prefs(context).getBoolean("auto_rotate_to_fit", false)

    fun setAutoRotateToFit(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("auto_rotate_to_fit", enabled).apply()
    }

    private const val PREFS_NAME = "miracast_settings"
    private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_RETURN_TO_APP_AFTER_CAST = "return_to_app_after_cast"

    /**
     * Start the receiver on boot.
     *
     * On by default: a TV receiver should always be available,
     * without opening the app after each restart.
     */
    fun isAutoStartOnBoot(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_START_ON_BOOT, true)

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_START_ON_BOOT, enabled).apply()
    }

    /** UI language as a BCP 47 tag, empty = system. Used by [AppLanguage]. */
    fun getLanguageTag(context: Context): String =
        prefs(context).getString(KEY_LANGUAGE, "") ?: ""

    fun setLanguageTag(context: Context, tag: String) {
        prefs(context).edit().putString(KEY_LANGUAGE, tag).apply()
    }

    /**
     * Stay on the settings page after a cast (remote Back / stopped from the phone).
     *
     * Off by default: most people want the TV home screen.
     * On: handy for changing settings or checking status.
     */
    fun isReturnToAppAfterCast(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RETURN_TO_APP_AFTER_CAST, false)

    fun setReturnToAppAfterCast(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RETURN_TO_APP_AFTER_CAST, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
