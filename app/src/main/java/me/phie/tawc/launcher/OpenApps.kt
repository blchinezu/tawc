package me.phie.tawc.launcher

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import me.phie.tawc.R
import me.phie.tawc.battery.AppPower
import me.phie.tawc.battery.Level
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.syncthing.SyncthingPage
import me.phie.tawc.terminal.TerminalWindows

/** An open window of a program, a website or a terminal. */
data class OpenApp(
    val id: String,
    val installId: String,
    /** Its tile, or empty. */
    val entryId: String,
    val name: String,
    /** What the window says about itself. */
    val title: String,
    val iconPath: String,
    val terminal: Boolean,
    val level: Level,
    val visible: Boolean,
    /** A terminal whose program ended and that stays for its output. */
    val ended: Boolean,
    /** Elapsed realtime. */
    val usedAt: Long,
) {
    fun state(context: Context): String = context.getString(
        when {
            ended -> R.string.open_ended
            visible -> R.string.open_on_screen
            level == Level.PAUSED -> R.string.open_paused
            level == Level.SLICED || level == Level.SLOW -> R.string.open_slowed
            else -> R.string.open_running
        },
    )
}

/** Every open window of all distros, the last used first. */
object OpenApps {
    private val windows = MutableStateFlow<List<OpenWindow>>(emptyList())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val all: StateFlow<List<OpenApp>> by lazy {
        combine(windows, TerminalWindows.changed, AppPower.levels) { w, _, levels -> list(w, levels) }
            .stateIn(scope, SharingStarted.Eagerly, list(windows.value, AppPower.levels.value))
    }

    /** The compositor's windows changed. */
    fun windowsAre(open: List<OpenWindow>) {
        windows.value = open
    }

    private fun list(open: List<OpenWindow>, levels: Map<String, Level>): List<OpenApp> {
        val asleep = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
        val programs = open.map { w ->
            // Started from a tile, it is that tile's app, whatever its window says.
            val launch = LaunchRegistry.get(w.activityId)
            val entry = launch?.desktopId ?: w.desktopId
            val distro = launch?.installId ?: w.installId
            // Syncthing's page may be shown by another distro's browser.
            val syncthing = SyncthingPage.installOf(distro, entry)
            OpenApp(
                w.activityId, syncthing ?: distro, if (syncthing != null) LauncherEntry.Builtin.SYNCTHING.id else entry,
                launch?.name?.ifEmpty { null } ?: w.desktopName.ifEmpty { w.title.ifEmpty { w.appId } },
                w.title, w.iconPath.ifEmpty { launch?.iconPath.orEmpty() },
                terminal = false, levels[w.activityId] ?: Level.NORMAL, w.visible, ended = false, w.lastFocusedAtMillis + asleep,
            )
        }
        val terminals = TerminalWindows.all().map { t ->
            OpenApp(
                t.id, t.installId, t.entryId, t.name, t.session?.title ?: "", t.iconPath,
                terminal = true, levels[t.id] ?: Level.NORMAL, t.visible, ended = t.session == null && t.ended != null, t.usedAt,
            )
        }
        return (programs + terminals).sortedByDescending { it.usedAt }
    }

    fun toFront(context: Context, app: OpenApp) {
        val c = context.applicationContext
        if (app.terminal) TerminalWindows.toFront(c, app.id) else NativeBridge.moveActivityToFront(c, app.id)
    }

    /** As its own close button does: it may ask first. */
    fun close(context: Context, app: OpenApp) {
        if (app.terminal) return TerminalWindows.closeCard(context.applicationContext, app.id)
        // A paused one can't answer.
        val pid = NativeBridge.openWindows().firstOrNull { it.activityId == app.id }?.pid ?: 0
        if (pid > 0) AppPower.wake(pid)
        NativeBridge.nativeCloseWindows(app.id)
    }
}
