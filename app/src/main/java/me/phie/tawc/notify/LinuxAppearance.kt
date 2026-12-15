package me.phie.tawc.notify

import android.content.Context
import android.os.Build
import android.util.Log
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.ui.ThemeMode
import java.io.File

/**
 * Light / dark and the accent colour for Linux apps
 * (notes/appearance.md). Modern toolkits read them from
 * [SettingsPortal] on each distro's session bus, live; GTK 3 apps get
 * `gtk-application-prefer-dark-theme` in the guest's
 * `~/.config/gtk-3.0/settings.ini`, read when they start.
 */
internal object LinuxAppearance {
    private const val TAG = "tawc"

    /** The portal's settings for the current [ThemeMode] and Android accent. */
    fun portalValues(context: Context): Map<String, Map<String, Variant>> =
        portalValues(ThemeMode.isDark(context), accent(context))

    fun portalValues(dark: Boolean, accent: List<Double>?): Map<String, Map<String, Variant>> {
        val keys = LinkedHashMap<String, Variant>()
        // 1 prefer dark, 2 prefer light.
        keys["color-scheme"] = Variant("u", if (dark) 1L else 2L)
        accent?.let { keys["accent-color"] = Variant("(ddd)", it) }
        keys["contrast"] = Variant("u", 0L)
        // GTK 4 takes every org.gnome.* key a portal leaves out from its
        // own table, which is not what it uses without a portal: the icon
        // theme is "gnome" (not a real theme, so Adwaita's icons went
        // missing) and the input method is "simple" (no text-input
        // protocol, so no soft keyboard). Empty means GTK's own choice,
        // which is the Wayland input method.
        val gnome = mapOf(
            "icon-theme" to Variant("s", "Adwaita"),
            "gtk-im-module" to Variant("s", ""),
        )
        return mapOf(SettingsPortal.APPEARANCE to keys, SettingsPortal.GNOME_INTERFACE to gnome)
    }

    /** Android's wallpaper accent (API 31+) as 0..1 RGB, or null. */
    private fun accent(context: Context): List<Double>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val c = context.applicationContext.getColor(android.R.color.system_accent1_500)
        return listOf((c shr 16) and 0xff, (c shr 8) and 0xff, c and 0xff).map { it / 255.0 }
    }

    /** The choice, Android's mode or its accent changed: tell running apps, update GTK 3 files. */
    fun changed(context: Context) {
        val app = context.applicationContext
        SessionBus.appearanceChanged()
        Thread {
            val dark = ThemeMode.isDark(app)
            val store = InstallationStore(app)
            for (inst in store.list()) {
                if (inst.state == Installation.State.READY) writeGtk3(store.rootfsDir(inst.id), dark)
            }
        }.apply { name = "tawc-appearance"; isDaemon = true }.start()
    }

    /**
     * Set `gtk-application-prefer-dark-theme` in [rootfs]'s
     * `/root/.config/gtk-3.0/settings.ini`, keeping everything else.
     */
    fun writeGtk3(rootfs: File, dark: Boolean) {
        if (!File(rootfs, "usr").isDirectory) return
        val file = File(rootfs, "root/.config/gtk-3.0/settings.ini")
        try {
            val old = if (file.isFile) file.readText() else ""
            val updated = withPreferDark(old, dark)
            if (updated == old) return
            file.parentFile?.mkdirs()
            file.writeText(updated)
        } catch (t: Throwable) {
            Log.w(TAG, "appearance: writing ${file.path} failed", t)
        }
    }

    /** [ini] with `gtk-application-prefer-dark-theme` set in its `[Settings]` group. */
    fun withPreferDark(ini: String, dark: Boolean): String {
        val line = "gtk-application-prefer-dark-theme=${if (dark) 1 else 0}"
        val lines = if (ini.isEmpty()) mutableListOf() else ini.trimEnd('\n').split('\n').toMutableList()
        var group = -1
        for ((i, l) in lines.withIndex()) {
            if (l.trim() == "[Settings]") { group = i; break }
        }
        if (group < 0) {
            if (lines.isNotEmpty()) lines += ""
            lines += "[Settings]"
            lines += line
            return lines.joinToString("\n", postfix = "\n")
        }
        var end = lines.size
        for (i in group + 1 until lines.size) {
            if (lines[i].trim().startsWith("[")) { end = i; break }
        }
        val existing = (group + 1 until end).firstOrNull {
            lines[it].substringBefore('=').trim() == "gtk-application-prefer-dark-theme"
        }
        if (existing != null) lines[existing] = line else lines.add(group + 1, line)
        return lines.joinToString("\n", postfix = "\n")
    }
}
