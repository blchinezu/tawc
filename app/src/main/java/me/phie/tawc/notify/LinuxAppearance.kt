package me.phie.tawc.notify

import android.content.Context
import android.os.Build
import android.util.Log
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.ui.ThemeMode
import java.io.File
import java.nio.file.Files

/**
 * Light / dark and the accent colour for Linux apps
 * (notes/appearance.md). Modern toolkits read them from
 * [SettingsPortal] on each distro's session bus, live; GTK 3 apps get
 * `gtk-application-prefer-dark-theme` in the guest's
 * `~/.config/gtk-3.0/settings.ini`, read when they start. That file also
 * gets [DOUBLE_CLICK_DISTANCE], and GTK 4's style file gets
 * [FILES_ICON_RULE].
 */
internal object LinuxAppearance {
    private const val TAG = "tawc"

    /**
     * GTK 3's `gtk-double-click-distance`: a second tap further than this
     * many logical px from the first starts a new click. GTK's 5 is under
     * a millimetre at TAWC's scale, so finger double taps (a folder in a
     * file chooser) failed; 48 is about 6 mm at scale 2. GTK 4 already
     * skips the check for touch. A value the user set stays.
     */
    const val DOUBLE_CLICK_DISTANCE = 48

    /**
     * Files puts a shadow of one pixel under every icon, as a CSS filter:
     * GTK 4 draws each icon aside and blurs it, again in every frame.
     * Without it scrolling makes two to three times the frames
     * (notes/performance.md). Thumbnails have a cheap one and keep it.
     */
    const val FILES_ICON_RULE = ".view .nautilus-image { filter: none; }"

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
     * Set `gtk-application-prefer-dark-theme` (and, when missing,
     * [DOUBLE_CLICK_DISTANCE]) in [rootfs]'s
     * `/root/.config/gtk-3.0/settings.ini`, keeping everything else.
     */
    fun writeGtk3(rootfs: File, dark: Boolean) {
        if (!File(rootfs, "usr").isDirectory) return
        val file = File(rootfs, "root/.config/gtk-3.0/settings.ini")
        try {
            val old = if (file.isFile) file.readText() else ""
            val updated = withSetting(
                withPreferDark(old, dark),
                "gtk-double-click-distance", DOUBLE_CLICK_DISTANCE.toString(), replace = false,
            )
            if (updated == old) return
            file.parentFile?.mkdirs()
            file.writeText(updated)
        } catch (t: Throwable) {
            Log.w(TAG, "appearance: writing ${file.path} failed", t)
        }
    }

    /**
     * Put [FILES_ICON_RULE] in [rootfs]'s `/root/.config/gtk-4.0/gtk.css`,
     * which every GTK 4 app loads over its own style. A link there is a
     * theme the user set up: it stays as it is.
     */
    fun writeGtk4(rootfs: File) {
        if (!File(rootfs, "usr").isDirectory) return
        val file = File(rootfs, "root/.config/gtk-4.0/gtk.css")
        try {
            if (listOf(file, file.parentFile!!).any { Files.isSymbolicLink(it.toPath()) }) return
            val old = if (file.isFile) file.readText() else ""
            val updated = withFilesIconRule(old)
            if (updated == old) return
            file.parentFile?.mkdirs()
            file.writeText(updated)
        } catch (t: Throwable) {
            Log.w(TAG, "appearance: writing ${file.path} failed", t)
        }
    }

    /** [css] with [FILES_ICON_RULE], unless it already says something about Files' icons. */
    fun withFilesIconRule(css: String): String {
        if (".nautilus-image" in css) return css
        val before = if (css.isEmpty() || css.endsWith("\n")) css else css + "\n"
        return before + "/* From TAWC: Files scrolls much faster without the shadow under its icons.\n" +
            "   To have it back, put your own rule for .nautilus-image here instead. */\n" +
            FILES_ICON_RULE + "\n"
    }

    /** [ini] with `gtk-application-prefer-dark-theme` set in its `[Settings]` group. */
    fun withPreferDark(ini: String, dark: Boolean): String =
        withSetting(ini, "gtk-application-prefer-dark-theme", if (dark) "1" else "0", replace = true)

    /** [ini] with [key] set to [value] in its `[Settings]` group; an
     *  existing [key] keeps its value unless [replace]. */
    fun withSetting(ini: String, key: String, value: String, replace: Boolean): String {
        val line = "$key=$value"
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
            lines[it].substringBefore('=').trim() == key
        }
        if (existing == null) lines.add(group + 1, line) else if (replace) lines[existing] = line
        return lines.joinToString("\n", postfix = "\n")
    }
}
