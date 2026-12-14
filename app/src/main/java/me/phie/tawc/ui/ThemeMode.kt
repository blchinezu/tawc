package me.phie.tawc.ui

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import me.phie.tawc.Settings

/**
 * [Settings.appearance] for TAWC's own screens; Linux apps follow the
 * same choice through [me.phie.tawc.notify.LinuxAppearance]
 * (notes/appearance.md).
 */
object ThemeMode {
    /** Apply the choice to every AppCompat screen. */
    fun apply() {
        AppCompatDelegate.setDefaultNightMode(
            when (Settings.appearance) {
                Settings.Appearance.FOLLOW -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                Settings.Appearance.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Settings.Appearance.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            },
        )
    }

    /**
     * Dark in effect: the forced choice, or Android's own mode. The
     * application context's configuration is the system's (AppCompat
     * overrides only its activities').
     */
    fun isDark(context: Context): Boolean = when (Settings.appearance) {
        Settings.Appearance.LIGHT -> false
        Settings.Appearance.DARK -> true
        Settings.Appearance.FOLLOW -> systemDark(context)
    }

    fun systemDark(context: Context): Boolean =
        (context.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
