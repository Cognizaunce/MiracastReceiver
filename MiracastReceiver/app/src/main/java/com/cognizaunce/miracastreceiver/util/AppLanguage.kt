package com.cognizaunce.miracastreceiver.util

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * In-app language switching.
 *
 * AppCompat per-app language: Android 13+ saves it system-wide.
 * Below 13 it is in memory only and for AppCompatActivity only, so
 * it is saved in [AppSettings], restored in [com.cognizaunce.miracastreceiver.MiracastApp]
 * and applied to services with [wrap].
 */
object AppLanguage {

    /** Languages, each in its own name so users can always find theirs. */
    val OPTIONS: List<Pair<String, String>> = listOf(
        "en" to "English",
        "ja" to "日本語",
        "ko" to "한국어",
        "ru" to "Русский",
        "fr" to "Français",
        "es" to "Español",
        "th" to "ไทย",
        "hi" to "हिन्दी"
    )

    /**
     * Index in [OPTIONS], -1 for system.
     * Compares language + region; system tags may include a script.
     */
    fun currentIndex(): Int {
        val selected = AppCompatDelegate.getApplicationLocales()[0] ?: return -1
        return OPTIONS.indexOfFirst { (tag, _) ->
            val option = Locale.forLanguageTag(tag)
            option.language == selected.language &&
                (option.country.isEmpty() || option.country == selected.country)
        }
    }

    /** Switch language; open screens are recreated. Empty = system. */
    fun apply(context: Context, tag: String) {
        AppSettings.setLanguageTag(context, tag)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    /** Restore at process start. Android 13+ does it itself; do not override (may have changed there). */
    fun restore(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val tag = AppSettings.getLanguageTag(context)
        if (tag.isNotEmpty()) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }
    }

    /** Apply the language to services. Android 13+ handles this. */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return base
        val config = Configuration(base.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocales(locales.unwrap() as android.os.LocaleList)
        } else {
            @Suppress("DEPRECATION")
            config.locale = locales[0]
        }
        return base.createConfigurationContext(config)
    }
}
