package me.phie.tawc.syncthing

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.launcher.DefaultBrowser
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.launcher.WebApps
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Syncthing's page as a website app of its own: one window, nothing but
 * the page, and a second tap brings it forward (notes/syncthing.md
 * "Opening the page"). The entry it launches is made up here; the tile is
 * [LauncherEntry.Builtin.SYNCTHING].
 */
internal object SyncthingPage {
    private val ID = LauncherEntry.Builtin.SYNCTHING.id

    /** Launch [entry] in [inst], the browser's distro, with [login]. */
    class Target(val inst: Installation, val entry: LauncherEntry, val login: WebApps.Login)

    /** When each distro's page was last asked for (`elapsedRealtime`). */
    private val asked = ConcurrentHashMap<String, Long>()

    /**
     * How to open [inst]'s page at [gui], or null without a Linux browser
     * for it. The browser is chosen as for any website of [inst]; if it has
     * none, TAWC's default browser in another distro. [started]: Syncthing
     * has only just been started. Blocking.
     */
    fun target(app: Context, inst: Installation, gui: SyncthingConfig.Gui, started: Boolean, link: () -> String): Target? {
        val here = EntryLauncher.isRunning(inst.id, ID) || WebApps.browserFor(app, inst, null) != null
        val (host, browser) = if (here) {
            inst to null
        } else {
            val ref = DefaultBrowser.current ?: return null
            val found = EntryLauncher.find(app, ref.installId, ref.desktopId) as? EntryLauncher.Found.Entry ?: return null
            found.inst to found.entry.id
        }
        val entry = LauncherEntry.builtin(app, LauncherEntry.Builtin.SYNCTHING).copy(
            id = if (here) ID else "$ID:${inst.id}",
            // Its own; none is looked for on the page.
            icon = "syncthing",
            iconPath = runCatching { iconFile(app) }.getOrDefault(""),
            builtin = null,
            web = WebApp(gui.baseUrl, browser = browser, kiosk = true),
        )
        val now = SystemClock.elapsedRealtime()
        val last = asked.put(inst.id, now)
        return Target(host, entry, WebApps.Login(started || loginMayBeOver(last, now, gui.sessionS), link))
    }

    /** The page renews its login while it is on screen, so that lasted at
     *  least from the [last] tap. Loading it again loses what is typed there. */
    fun loginMayBeOver(last: Long?, now: Long, sessionS: Long): Boolean = last == null || now - last >= sessionS * 1000

    /** Whose page a window or launch named [desktopId] in [installId] is, or null. */
    fun installOf(installId: String, desktopId: String): String? = when {
        desktopId == ID -> installId
        desktopId.startsWith("$ID:") -> desktopId.removePrefix("$ID:")
        else -> null
    }

    /** The tile's logo as a file, for the splash and Android's recents. */
    @SuppressLint("ResourceType") // A PNG as it is.
    private fun iconFile(app: Context): String {
        val png = app.resources.openRawResource(R.drawable.ic_syncthing).use { it.readBytes() }
        val file = File(app.cacheDir, "ic_syncthing.png")
        if (file.length() != png.size.toLong()) file.writeBytes(png)
        return file.path
    }
}
