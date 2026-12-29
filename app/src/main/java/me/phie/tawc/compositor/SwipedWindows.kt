package me.phie.tawc.compositor

import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.phie.tawc.battery.AppGroup
import me.phie.tawc.battery.AppPower
import me.phie.tawc.battery.BrowserLink
import me.phie.tawc.battery.BrowserReport
import me.phie.tawc.launcher.Launch
import me.phie.tawc.launcher.LauncherStore
import java.io.File

/**
 * Swiped away in Android's recent apps means closed, as for any Android app
 * (notes/multi-activity.md "Swiped away"). The compositor asks the window to
 * close; one whose program has a question first ("Leave page?", "Save?") has
 * no place left to show it, so it is closed without: a browser's window by
 * the browser, any other one by ending its program.
 */
internal object SwipedWindows {
    private const val TAG = "tawc"
    /** A browser that asks nothing has closed its window by then. */
    private const val ASK_MS = 1_500L
    /** A program gets this long to close its window... */
    private const val CLOSE_MS = 6_000L
    /** ...and this long to end when told to. */
    private const val END_MS = 10_000L
    /** ...and this long without a window. */
    private const val LEFT_MS = 3_000L
    private const val NEW_MS = 500L
    private const val LOOK_MS = 250L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Swiped splashes: distro and entry. A few, since not every window comes. */
    private val splashes = object : LinkedHashMap<String, Pair<String, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, String>>) = size > 20
    }

    /** The Activity [id] of [app] (distro and entry, where known) was swiped away, and its windows asked to close. */
    fun closed(context: Context, id: String, app: Pair<String, String>?) {
        val appContext = context.applicationContext
        scope.launch { follow(appContext, id, app) }
    }

    /** [launch]'s splash was: its window is closed when it comes ([came]). */
    fun splashClosed(launch: Launch) = synchronized(splashes) {
        splashes[launch.id] = launch.installId to launch.desktopId
    }

    /** The splash of window [id] was, or, without one, all other windows of its program just now. */
    fun came(context: Context, id: String) {
        val app = synchronized(splashes) { splashes.remove(id) }
        scope.launch {
            // It may not hear it yet.
            delay(NEW_MS)
            val late = if (app == null) pids(id).firstOrNull { it > 0 } else null
            if (!askToClose(id)) follow(context, id, app)
            // LibreOffice stays without a window then, and opens no new one.
            if (late != null) endWithoutWindow(late)
        }
    }

    private suspend fun askToClose(id: String): Boolean {
        repeat(3) {
            NativeBridge.nativeCloseWindows(id)
            if (isGone(id, ASK_MS)) return true
            delay(NEW_MS)
        }
        return false
    }

    /** Ends the program of [pid], unless it does by itself or has a window again. */
    private suspend fun endWithoutWindow(pid: Int) {
        val group = AppGroup.of(listOf(pid)).firstOrNull() ?: return
        suspend fun hasEnded(ms: Long) = waitFor(ms) { !File("/proc/$pid").exists() }
        fun hasWindow() = NativeBridge.openWindows().any { it.pid in group.roots }
        if (hasEnded(LEFT_MS) || hasWindow()) return
        Log.i(TAG, "swiped away: ending $pid, which stayed without a window")
        signal(listOf(pid), group, OsConstants.SIGTERM, AppPower.TERMINATE)
        if (hasEnded(END_MS) || hasWindow()) return
        signal(listOf(pid), group, OsConstants.SIGKILL, AppPower.KILL)
    }

    private suspend fun follow(context: Context, id: String, app: Pair<String, String>?) {
        if (isGone(id, ASK_MS)) return
        val isSite = app != null && LauncherStore(context).fields(app.first, app.second)?.web != null
        val until = SystemClock.uptimeMillis() + CLOSE_MS - ASK_MS
        while (!closeInBrowser(id, app?.second.orEmpty(), isSite)) {
            if (isGone(id, LOOK_MS)) return
            if (SystemClock.uptimeMillis() >= until) break
        }
        if (isGone(id, until - SystemClock.uptimeMillis())) return
        end(id, app?.second ?: id)
    }

    /** True once a browser that listens knows, or there is none. */
    private fun closeInBrowser(id: String, entryId: String, isSite: Boolean): Boolean {
        val browser = pids(id).firstNotNullOfOrNull(BrowserLink::of) ?: return true
        val window = windowToClose(browser.report, entryId, isSite) ?: return false
        Log.i(TAG, "swiped away: closing ${entryId.ifEmpty { id }} without its question")
        browser.close(window)
        return true
    }

    /** The browser's number of the window: 0 is the normal one that was asked last. Null: it isn't known yet. */
    internal fun windowToClose(report: BrowserReport?, entryId: String, isSite: Boolean): Int? {
        val site = report?.windows?.firstOrNull { it.site.isNotEmpty() && it.site == entryId }
        return site?.key ?: 0.takeUnless { isSite || report == null }
    }

    private suspend fun end(id: String, name: String) {
        while (true) {
            val pid = pids(id).firstOrNull { it > 0 } ?: return
            val group = AppGroup.of(listOf(pid)).firstOrNull() ?: return
            val windows = NativeBridge.openWindowsFlow() ?: return
            // The user's other windows of the program would go with it.
            if (windows.value.any { it.pid in group.roots }) {
                windows.first { open -> open.none { it.pid in group.roots } }
                // That may have been all it waited for.
                if (isGone(id, ASK_MS)) return
                continue
            }
            Log.i(TAG, "swiped away: ending $name")
            signal(pids(id), group, OsConstants.SIGTERM, AppPower.TERMINATE)
            if (isGone(id, END_MS)) return
            Log.i(TAG, "swiped away: killing $name")
            signal(pids(id), group, OsConstants.SIGKILL, AppPower.KILL)
            return
        }
    }

    private fun signal(windows: List<Int>, group: AppGroup, signal: Int, what: Int) {
        if (!group.tty) {
            NativeBridge.nativeAppSignal(group.roots, group.sids, what)
            return
        }
        // Started in a terminal, which stays.
        for (pid in windows.filter { it > 0 }.distinct()) {
            try {
                Os.kill(pid, signal)
            } catch (_: ErrnoException) {
            }
        }
    }

    private suspend fun isGone(id: String, ms: Long): Boolean = waitFor(ms) { pids(id).isEmpty() }

    private suspend fun waitFor(ms: Long, done: () -> Boolean): Boolean {
        val until = SystemClock.uptimeMillis() + ms
        while (true) {
            if (done()) return true
            val left = until - SystemClock.uptimeMillis()
            if (left <= 0) return false
            delay(minOf(left, LOOK_MS))
        }
    }

    /** Of the windows that are left. One that comes up elsewhere (its tile was tapped again) isn't among them. */
    private fun pids(id: String): List<Int> = NativeBridge.nativeWindowPids(id)?.toList().orEmpty()
}
