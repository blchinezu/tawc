package me.phie.tawc.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.phie.tawc.Settings
import me.phie.tawc.audio.AudioBridge
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.notify.SessionBus
import me.phie.tawc.session.Capture
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.share.ScreenShares
import me.phie.tawc.terminal.TerminalWindow
import me.phie.tawc.terminal.TerminalWindows
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Saves battery by slowing down, pausing and closing Linux apps
 * (notes/battery.md): follows their windows and what they are used for, asks
 * [PowerPolicy], and acts through the compositor library's app_control.rs.
 *
 * Everything runs on one executor thread; the entry points only queue. Its
 * timers stand still while the device sleeps, which is fine: a sleeping
 * device runs no app either, and nothing here may wake it up.
 *
 * A browser that says which process shows which window ([BrowserLink]) is
 * more than one thing: each window is a [Part] with a level of its own, and
 * the app's level is that of the browser itself, which serves them all.
 */
internal object AppPower {
    private const val TAG = "tawc"
    /** While a download or an install is running, look again this often. */
    private const val BUSY_CHECK_MS = 30_000L
    /** Closing waits this long after it is due: the device may have just
     *  woken up because the user is coming back. */
    private const val CLOSE_ARM_MS = 5_000L
    /** An app gets this long to close when asked. */
    private const val CLOSE_WAIT_MS = 30_000L
    private const val TERMINATE_WAIT_MS = 5_000L
    /** A sound device goes this long after the last app that could use it. */
    private const val DEVICE_ALONE_MS = 60_000L
    /** After its last window an app gets this long to end by itself. */
    private const val LEFTOVER_CHECK_MS = 5_000L
    /** How long PipeWire's "offers no device" is believed: asking starts a
     *  program in the distro, and a browser is paused many times a day. */
    private const val NO_DEVICE_MS = 10 * 60_000L
    /** What a browser said this short ago still holds. */
    private const val HEARD_MS = 2_000L
    /** Without an answer it is asked again after this. */
    private const val LOOK_AGAIN_MS = 3_000L
    /** An older question to it says nothing about now. */
    private const val GIVE_UP_MS = 10_000L
    /** Pages that stand still run for [PowerPolicy.SLICE_RUN_MS] this often:
     *  what a server sends them piles up in memory until they read it. */
    private const val BREATH_MS = 60_000L
    /** Looked at this often, they also run when it has grown by this much... */
    private const val PILE_CHECK_MS = 5_000L
    private const val PILE_BYTES = 32L shl 20
    /** A rough look that moved by this calls for a close one. */
    private const val LOOK_BYTES = 16L shl 20
    /** ...until they have read it, but no longer than this. */
    private const val CATCH_UP_MS = 5_000L
    private const val CATCH_UP_LOOK_MS = 100L
    /** Pages that weren't done by then go on after this. */
    private const val BEHIND_MS = 1_000L
    /** A page that is to load again waits this long for a network. */
    private const val NETWORK_WAIT_MS = 30_000L
    private const val NETWORK_CHECK_MS = 300L
    /** The old page stands still until it is replaced, but no longer than this. */
    private const val REPLACE_MS = 5_000L

    // app_control.rs
    private const val PAUSE = 0
    private const val RESUME = 1
    internal const val TERMINATE = 2
    internal const val KILL = 3

    private data class Window(
        val id: String,
        val pid: Int,
        val installId: String,
        val entryId: String,
        val x11: Boolean,
        val visible: Boolean,
        /** One of TAWC's own terminals ([TerminalWindows]); [pid] is its shell. */
        val terminal: Boolean = false,
    )

    /** [own]: the app has choices of its own. [web]: the website it is. */
    private class Rules(val own: Boolean, val rules: BatteryRules, val web: WebApp?)

    private enum class Closing(val waitMs: Long) {
        ASKED(CLOSE_WAIT_MS),
        TERMINATED(TERMINATE_WAIT_MS),
        KILLED(TERMINATE_WAIT_MS),
    }

    /** One window of a browser, by the browser's own number. [site]: the
     *  website tile it belongs to, empty for a normal window. */
    private class Part(val key: Int, val site: String) {
        var visible = true
        var hiddenAt = 0L
        var inUse = false
        var usedAt = 0L
        var level = Level.NORMAL
        /** Uptimes, as in [App]. */
        var closeDueAt = 0L
        var closingUntil = 0L
        /** The browser was told to close it without a question. */
        var forced = false
        var refusedClose = false
        val closing get() = closingUntil > 0L
    }

    /** One running app: processes that are paused and closed together. */
    private class App(val roots: IntArray, val sids: IntArray, val tty: Boolean) {
        var windows: List<Window> = emptyList()
        /** [windows] are gone, but it may still run (see [AppPower.windowless]). */
        var windowless = false
        /** When to see whether it does. */
        var leftoverCheckAt = 0L
        var level = Level.NORMAL
        var throttled = false
        /** Woken for something, or a window of it was closed. */
        var wokenAt = 0L
        /** The microphone, a camera, sound or a share was in use then. */
        var usedAt = 0L
        /** A download or an install was running then... */
        var busyAt = 0L
        /** ...and counts as running until then. */
        var busyUntil = 0L
        /** When to look for one again while it runs in slices. */
        var sliceCheckAt = 0L
        /** Known since [describe]. */
        var pids: Set<Int> = emptySet()
        var programs: List<String> = emptyList()
        /** Offers a microphone or speaker to other apps. */
        var soundDevice = false
        /** PipeWire didn't say; when to ask again. */
        var askDeviceAt = 0L
        /** It said no for these processes, which holds for a while. */
        var noDevice: Set<Int> = emptySet()
        var noDeviceUntil = 0L
        /** Something that could use the device runs beside it, or did. */
        var company = false
        var hadCompany = false
        var aloneSince = 0L
        /** Uptime at which closing became due. */
        var closeDueAt = 0L
        var closing: Closing? = null
        var closingUntil = 0L
        var refusedClose = false
        var slicer: ScheduledFuture<*>? = null
        var watches: List<Closeable> = emptyList()

        /** A browser's windows by their number; empty if it is one thing. */
        val parts = LinkedHashMap<Int, Part>()
        /** Its normal windows, those on screen, and when one came there or was closed. */
        var normal: Set<String> = emptySet()
        var normalShown: Set<String> = emptySet()
        var normalChangedAt = 0L
        /** Until then the browser runs for a window that TAWC closed... */
        var runUntil = 0L
        /** ...and all pages for something that woke it. */
        var pagesRunUntil = 0L
        /** Page processes that stand still, those that run in slices, and
         *  those on slow cores while the browser isn't. */
        var stopped: Set<Int> = emptySet()
        var sliced: Set<Int> = emptySet()
        var slowed: Set<Int> = emptySet()
        /** Pages with a running sound stream, and until when that is believed. */
        val sounding = HashMap<Int, Long>()
        var lookedAt = 0L
        /** A page of it has sound, a call or the like, by its own word. */
        var pagesInUse = false
        var breathAt = 0L
        /** Lets [sliced] and [stopped] pages run for a moment. */
        var pageTimer: ScheduledFuture<*>? = null
        var breathing: Set<Int> = emptySet()
        /** The least that browser and pages held since they last caught up; 0: unknown. */
        var held = 0L
        /** When last looked at closely, and what a rough look said then. */
        var heldNow = 0L
        var heldRoughly = 0L
        /** The most, when they began to. */
        var heldMost = 0L
        /** They didn't get through everything. */
        var behind = false
        /** Uptime until which they may go on reading. */
        var catchUpUntil = 0L
        /** Page processes by window that don't run anymore, as the window
         *  loads again, and until when (uptime) at the latest. */
        val outgoing = HashMap<Int, Set<Int>>()
        var outgoingUntil = 0L

        val installId get() = windows.first().installId
        val visible get() = windows.any { it.visible }
        /** With a terminal in it that isn't TAWC's: whatever runs there is the user's to stop. What was
         *  started from one of TAWC's own terminals goes with that. */
        val leftAlone get() = tty && windows.none { it.terminal }
        fun overlaps(other: App) = roots.any { it in other.roots } || sids.any { it in other.sids }
        fun isSame(other: App) = roots.contentEquals(other.roots) && sids.contentEquals(other.sids)
        override fun toString() = windows.firstOrNull()?.run { entryId.ifEmpty { id } } ?: roots.joinToString()
    }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tawc-power").apply { isDaemon = true }
    }

    @Volatile private var windows: List<Window> = emptyList()
    /** The two halves of [windows]. */
    private var programs: List<Window> = emptyList()
    private var terminals: List<Window> = emptyList()
    @Volatile private var charging = false
    /** Distros with a terminal or a remote login. */
    @Volatile private var shells: Set<String> = emptySet()

    // Executor thread only.
    private var apps: List<App> = emptyList()
    /** Still followed without a window: a sound device, which serves other
     *  apps without one (Easy Effects), and what is left of a force close. */
    @Volatile private var windowless: List<App> = emptyList()
    private val hiddenAt = HashMap<String, Long>()
    /** Windows that just came back on screen, and since when they were hidden. */
    private val returned = HashMap<String, Long>()
    /** Windows that were paused since they were last on screen. */
    private val stoodStill = HashSet<String>()
    /** Websites whose page is to load again, and how long they wait for a network. */
    private val reloads = HashMap<String, Long>()
    private var inUse = false
    private var sharing = false
    /** [inUse] and [sharing], or they just ended. */
    private var usedNow = false
    private var sharedNow = false
    private var unpluggedAt = 0L
    private var next: ScheduledFuture<*>? = null
    private var nextAt = 0L
    private val rules = HashMap<Pair<String, String>, Rules>()
    private val supported = HashMap<String, Boolean>()

    /** Windows asked to close, until when (uptime) they stay where they are. */
    private val askedToClose = ConcurrentHashMap<String, Long>()

    /** How many programs' windows and how many terminals are paused. */
    data class Paused(val windows: Int = 0, val terminals: Int = 0)

    private val mutablePausedWindows = MutableStateFlow<Map<String, Paused>>(emptyMap())
    /** For the notifications, by distro. */
    val pausedWindows: StateFlow<Map<String, Paused>> get() = mutablePausedWindows

    private val mutableLevels = MutableStateFlow<Map<String, Level>>(emptyMap())
    /** What is done to the app or website in each window, by the window's id; none for one that runs normally. */
    val levels: StateFlow<Map<String, Level>> get() = mutableLevels

    /** `Application.onCreate`. */
    fun init(context: Context) {
        app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val now = intent.action == Intent.ACTION_POWER_CONNECTED
                    if (now == charging) return
                    charging = now
                    queue { if (!now) unpluggedAt = SystemClock.elapsedRealtime() }
                }
            },
            filter,
        )
        charging = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 } ?: false
        CoroutineScope(Dispatchers.Default).launch {
            SessionHolds.reasons.map { reasons ->
                reasons.mapNotNullTo(HashSet()) {
                    when (it) {
                        is Reason.Terminal -> it.distroId
                        is Reason.Remote -> it.distroId
                        else -> null
                    }
                }
            }.distinctUntilChanged().collect {
                shells = it
                useChanged()
            }
        }
        // An app's choices, also those that come from another device.
        CoroutineScope(Dispatchers.Default).launch {
            LauncherStore.writes.drop(1).collect { settingsChanged() }
        }
    }

    /** After the compositor library is loaded: an earlier TAWC that crashed
     *  may have left paused programs. Before any program can start. */
    fun resumeLeftovers() {
        val n = NativeBridge.nativeResumeLeftovers()
        if (n > 0) Log.i(TAG, "battery: continued $n stopped processes")
    }

    /** The open windows, or anything about them, changed. */
    fun windowsChanged(open: List<OpenWindow>) {
        if (!::app.isInitialized || !Settings.batterySaving) return
        val now = open.filter { it.pid > 0 && it.installId.isNotEmpty() }
            .map {
                // Started from a tile, it is that tile's app, whatever its
                // window says (LibreOffice's start dialog).
                val launch = LaunchRegistry.get(it.activityId)
                Window(it.activityId, it.pid, it.installId, launch?.desktopId ?: it.desktopId, it.x11, it.visible)
            }
        changed { programs = now }
    }

    /** The same for the terminal windows. */
    fun terminalsChanged(open: List<TerminalWindow>) {
        if (!::app.isInitialized || !Settings.batterySaving) return
        val now = open.filter { it.pid > 0 }.map { Window(it.id, it.pid, it.installId, it.entryId, x11 = false, it.visible, terminal = true) }
        changed { terminals = now }
    }

    private fun changed(change: () -> Unit) {
        synchronized(this) {
            change()
            val now = (programs + terminals).sortedBy { it.id }
            // Mostly titles and focus.
            if (now == windows) return
            windows = now
        }
        queue()
    }

    /** The microphone, the cameras, sound, a screen share or a terminal started or ended. */
    fun useChanged() {
        if (windows.isNotEmpty() || windowless.isNotEmpty()) queue()
    }

    /** The battery choices of a distro or an app changed. */
    fun settingsChanged() = queue {
        rules.clear()
        supported.clear()
    }

    /** Whether the window [activityId] wants to come to the front only
     *  because it was asked to close and has a question. Any thread. */
    fun staysBehind(activityId: String): Boolean = SystemClock.uptimeMillis() < (askedToClose[activityId] ?: 0L)

    private fun ask(w: Window) {
        val now = SystemClock.uptimeMillis()
        askedToClose.values.removeIf { it < now }
        askedToClose[w.id] = now + CLOSE_WAIT_MS
        if (w.terminal) main.post { TerminalWindows.closeCard(app, w.id) } else NativeBridge.nativeCloseWindows(w.id)
    }

    /** Something needs an answer from process [pid]: let its app run for a
     *  while if it is paused. Any thread. */
    fun wake(pid: Int) {
        if (pid <= 0 || (windows.isEmpty() && windowless.isEmpty())) return
        askedToClose.clear()
        executor.execute { (apps + windowless).firstOrNull { pid in it.pids || pid in it.roots }?.let(::wake) }
    }

    private fun wake(a: App) {
        if (a.level < Level.SLICED && a.stopped.isEmpty() && a.sliced.isEmpty()) return
        a.wokenAt = SystemClock.elapsedRealtime()
        a.pagesRunUntil = a.wokenAt + PowerPolicy.SETTLE_MS
        evaluate()
    }

    /** The browser with the main process [pid] opened, moved or closed a
     *  page: often one that is needed now. Any thread. */
    fun browserChanged(pid: Int) {
        if (windows.isEmpty()) return
        executor.execute {
            val a = apps.firstOrNull { pid in it.roots } ?: return@execute
            try {
                step(a)?.let(::recheckIn)
                noteStill()
            } catch (t: Throwable) {
                leaveAlone(t)
            }
            countPaused()
        }
    }

    /** The browser [pid] has given [window] a new page, or didn't want to. Any thread. */
    fun pageReplaced(pid: Int, window: Int) {
        executor.execute {
            val a = apps.firstOrNull { pid in it.roots } ?: return@execute
            if (a.outgoing.remove(window) != null) holdPages(a)
        }
    }

    private fun queue(first: () -> Unit = {}) {
        if (!::app.isInitialized) return
        executor.execute {
            first()
            evaluate()
        }
    }

    private fun evaluate() {
        next?.cancel(false)
        next = null
        try {
            followVisible()
            // First, so that the old page doesn't get to run.
            reloadReturned()
            continueShown()
            follow()
            (apps + windowless).mapNotNull { step(it) }.minOrNull()?.let(::recheckIn)
            noteStill()
        } catch (t: Throwable) {
            leaveAlone(t)
        }
        countPaused()
    }

    /** Evaluate again in [ms], or earlier if that was planned. */
    private fun recheckIn(ms: Long) {
        val at = SystemClock.uptimeMillis() + ms.coerceAtLeast(100)
        if (next?.isDone == false && nextAt <= at) return
        next?.cancel(false)
        nextAt = at
        next = executor.schedule(::evaluate, ms.coerceAtLeast(100), TimeUnit.MILLISECONDS)
    }

    private fun leaveAlone(t: Throwable) {
        Log.e(TAG, "battery: leaving all apps alone", t)
        for (a in apps + windowless) {
            runCatching { endOutgoing(a) }
            runCatching { release(a) }
            runCatching { setLevel(a, Level.NORMAL) }
        }
    }

    private fun countPaused() {
        val paused = HashMap<String, Paused>()
        for (a in apps) {
            val distro = a.windows.firstOrNull()?.installId ?: continue
            val terminals = if (a.level == Level.PAUSED) a.windows.count { it.terminal } else 0
            val n = if (a.level == Level.PAUSED) a.windows.size - terminals else {
                val (sites, normal) = a.parts.values.filter { it.level == Level.PAUSED }.partition { it.site.isNotEmpty() }
                sites.size + minOf(normal.size, a.windows.count { !it.visible && a.parts.values.none { p -> p.site == it.entryId } })
            }
            if (n + terminals == 0) continue
            val before = paused[distro] ?: Paused()
            paused[distro] = Paused(before.windows + n, before.terminals + terminals)
        }
        mutablePausedWindows.value = paused
        mutableLevels.value = apps.flatMap { a -> a.windows.map { it.id to levelOf(a, it) } }.filter { it.second != Level.NORMAL }.toMap()
    }

    private fun levelOf(a: App, w: Window): Level {
        if (w.visible || a.level == Level.PAUSED || a.parts.isEmpty()) return a.level
        val own = a.parts.values.filter { it.site == w.entryId }.ifEmpty { a.parts.values.filter { it.site.isEmpty() } }
        return maxOf(a.level, own.minOfOrNull { it.level } ?: Level.NORMAL)
    }

    /** Which windows stand still, for when they are back on screen. */
    private fun noteStill() {
        for (a in apps) for (w in a.windows) {
            if (!w.visible && (reloads.remove(w.id) != null || standsStill(a, w))) stoodStill += w.id
        }
    }

    /**
     * A website that was paused loads its page again when it is back on
     * screen, if its entry says so. Its old page doesn't go on: it would
     * first work through all that came in meanwhile.
     */
    private fun reloadReturned() {
        val now = SystemClock.elapsedRealtime()
        for (w in windows) if (w.visible) {
            val a = apps.firstOrNull { a -> a.windows.any { it.id == w.id } } ?: continue
            val since = returned.remove(w.id)
            val paused = stoodStill.remove(w.id) || (since != null && wasDue(a, w, since, now))
            val web = rulesOf(w.entryId, w.installId).web?.takeIf { it.reload } ?: continue
            if (since != null) {
                Log.i(TAG, "battery: ${w.entryId} back after ${(now - since) / 1000} s, ${if (paused) "loads again" else "goes on"}")
            }
            if (paused) reloads[w.id] = now + NETWORK_WAIT_MS
            val until = reloads[w.id] ?: continue
            val browser = BrowserLink.of(w.pid)
            val window = browser?.report?.windows?.firstOrNull { it.site == w.entryId }
            if (browser == null || window == null) {
                reloads.remove(w.id)
                continue
            }
            if (paused) {
                a.outgoing[window.key] = BrowserPages.only(browser.report!!, window.key)
                a.outgoingUntil = SystemClock.uptimeMillis() + REPLACE_MS
                holdPages(a)
            }
            // Without a network there would be an error instead of the page.
            if (!web.isLocal && !WebApps.online(app)) {
                if (now < until) recheckIn(NETWORK_CHECK_MS) else reloads.remove(w.id)
                continue
            }
            reloads.remove(w.id)
            browser.reload(window.key)
        }
        returned.clear()
    }

    private fun standsStill(a: App, w: Window): Boolean {
        if (a.level == Level.PAUSED) return true
        if (a.stopped.isEmpty()) return false
        val report = BrowserLink.of(w.pid)?.report ?: return false
        val key = report.windows.firstOrNull { it.site == w.entryId }?.key ?: return false
        val pages = report.pages.filter { it.window == key }
        return pages.isNotEmpty() && pages.all { it.pid in a.stopped }
    }

    private fun wasDue(a: App, w: Window, since: Long, now: Long): Boolean {
        if (a.leftAlone || !supported(a.installId)) return false
        val part = a.parts.values.firstOrNull { it.site == w.entryId }
        return PowerPolicy.wasDue(
            rulesOf(w.entryId, w.installId).rules, charging, since,
            lastUse = maxOf(part?.usedAt ?: a.usedAt, a.busyAt),
            unpluggedAt = unpluggedAt,
            inUse = (part?.inUse ?: inUse) || sharing || now < a.busyUntil,
            soundDevice = a.soundDevice && a.company,
            now = now,
        )
    }

    /** What is on screen again runs before anything else is looked at. */
    private fun continueShown() {
        val shown = windows.filter { it.visible }.mapTo(HashSet()) { it.id }
        for (a in apps) {
            if (a.windows.none { !it.visible && it.id in shown }) continue
            a.windows = a.windows.map { it.copy(visible = it.id in shown) }
            if (a.level >= Level.SLICED || a.stopped.isNotEmpty() || a.sliced.isNotEmpty()) step(a)
        }
    }

    private fun followVisible() {
        val now = SystemClock.elapsedRealtime()
        for (w in windows) {
            if (!w.visible) hiddenAt.putIfAbsent(w.id, now) else hiddenAt.remove(w.id)?.let { returned[w.id] = it }
        }
        val ids = windows.mapTo(HashSet()) { it.id }
        hiddenAt.keys.retainAll(ids)
        stoodStill.retainAll(ids)
        reloads.keys.retainAll(ids)
    }

    /** Bring [apps] up to date with [windows]. */
    private fun follow() {
        val now = SystemClock.elapsedRealtime()
        val open = windows
        val before = inUse to sharing
        sharing = ScreenShares.active
        inUse = sharing || Capture.recording || AudioBridge.playing
        usedNow = inUse || before.first
        sharedNow = sharing || before.second

        val old = (apps + windowless).toMutableList()
        apps = groups(open).map { fresh ->
            val known = old.firstOrNull { it.isSame(fresh) } ?: return@map fresh.also { it.wokenAt = now }
            old.remove(known)
            val gone = known.windows.filter { w -> fresh.windows.none { it.id == w.id } }
            // It may have questions about a window that was just closed. After
            // one that TAWC closed the others' time goes on.
            if (gone.any { !askedToClose.containsKey(it.id) }) known.wokenAt = now
            if (gone.isNotEmpty()) known.runUntil = now + PowerPolicy.SETTLE_MS
            known.windows = fresh.windows
            known.windowless = false
            known
        }
        windowless = old.filter { a ->
            if (!a.windowless) {
                a.windowless = true
                a.windows = a.windows.map { it.copy(visible = false) }
                a.leftoverCheckAt = now + LEFTOVER_CHECK_MS
                a.wokenAt = now
                endOutgoing(a)
                release(a)
                setLevel(a, Level.NORMAL)
            }
            stillMatters(a, now).also { if (!it) setLevel(a, Level.NORMAL) }
        }
    }

    /** Whether to go on following [a], which has no window anymore. */
    private fun stillMatters(a: App, now: Long): Boolean {
        // Its processes may be part of an entry in [apps] now.
        // What a closed terminal left behind was started to outlive it.
        if (a.tty || a.refusedClose || apps.any { it.overlaps(a) }) return false
        if (now < a.leftoverCheckAt) return true
        describe(a, now)
        return a.pids.isNotEmpty() && (a.soundDevice || a.closing != null)
    }

    private fun groups(open: List<Window>): List<App> {
        if (open.isEmpty()) return emptyList()
        return AppGroup.of(open.map { it.pid }).map { group ->
            App(group.roots, group.sids, group.tty).also { a -> a.windows = open.filter { it.pid in a.roots } }
        }
    }

    /** Bring [a] to where it should be. Returns the milliseconds after which
     *  to look again, if time changes anything. */
    private fun step(a: App): Long? {
        // Only tawcroot was tried.
        if (a.leftAlone || !supported(a.installId)) {
            for (w in a.windows) limitFrameRate(w, false)
            release(a)
            setLevel(a, Level.NORMAL)
            return null
        }
        val now = SystemClock.elapsedRealtime()
        val browser = a.roots.asList().firstNotNullOfOrNull(BrowserLink::of)
        val outgoing = a.outgoingUntil - SystemClock.uptimeMillis()
        if (outgoing <= 0 || !a.visible || browser?.ending != false) endOutgoing(a) else if (a.outgoing.isNotEmpty()) recheckIn(outgoing)
        if (browser?.ending == true) {
            // It waits for each of its pages.
            release(a)
            setLevel(a, Level.NORMAL)
            return null
        }
        val used = browser?.report?.inUse == true
        if (used || a.pagesInUse) a.usedAt = now
        a.pagesInUse = used
        val report = browser?.report?.takeIf { it.windows.size > 1 && !a.windowless }
        if (report == null) release(a) else followParts(a, browser.pid, report, now)
        if (a.visible) {
            a.refusedClose = false
            a.closing = null
        }
        a.closing?.let { return continueClosing(a, it) }
        val r = rulesOf(a)
        for (w in a.windows) if (w.visible) {
            val part = a.parts.values.firstOrNull { it.site == w.entryId || (it.site.isEmpty() && w.id in a.normal) }
            val own = if (part == null) r else rulesOf(a, part)
            limitFrameRate(w, own.foreground == PowerMode.THROTTLED && !(own.onlyOnBattery && charging))
        }
        if (a.askDeviceAt in 1..now) describe(a, now)
        followSoundDevice(a, now)
        if (servesX11Paste(a)) {
            a.busyAt = now
            a.busyUntil = now + BUSY_CHECK_MS
        }
        // Whose sound or call it is isn't known, but not that of an app
        // that stands still. Its window could be the shared one.
        val paused = a.level == Level.PAUSED
        if (if (paused) sharedNow else usedNow) a.usedAt = now
        val lastUse = maxOf(a.usedAt, a.busyAt)
        val hidden = a.windows.maxOf { hiddenAt[it.id] ?: 0L }
        val unplugged = if (r.onlyOnBattery) unpluggedAt else 0L
        val idleSince = maxOf(hidden, a.wokenAt, unplugged, lastUse)
        val state = PowerPolicy.State(
            visible = a.visible,
            inUse = (if (paused) sharing else inUse) || used || now < a.busyUntil,
            idleSince = idleSince,
            settleMs = if (a.usedAt > 0 && idleSince == a.usedAt) PowerPolicy.AFTER_USE_MS else PowerPolicy.SETTLE_MS,
            soundDevice = a.soundDevice && a.company,
            refusedClose = a.refusedClose,
        )
        var decision = PowerPolicy.decide(r, charging, state, now)
        val check = decision.level != a.level || (a.level == Level.SLICED && now >= a.sliceCheckAt)
        if (decision.level >= Level.SLICED && check) {
            if (a.level < Level.SLICED) describe(a, now)
            if (busy(a)) {
                a.busyAt = now
                a.busyUntil = now + BUSY_CHECK_MS
                decision = PowerPolicy.decide(r, charging, state.copy(inUse = true), now)
            } else {
                a.sliceCheckAt = now + BUSY_CHECK_MS
                decision = PowerPolicy.decide(r, charging, state.copy(soundDevice = a.soundDevice && a.company), now)
            }
        }
        if (a.soundDevice && a.hadCompany && !a.company && r.after == PowerMode.CLOSE && !(r.onlyOnBattery && charging)) {
            decision = PowerPolicy.afterCompany(decision, state, maxOf(a.aloneSince, idleSince) + DEVICE_ALONE_MS, now)
        }

        if (decision.level >= Level.SLICED && now < a.runUntil) {
            decision = PowerPolicy.Decision(Level.NORMAL, a.runUntil)
        }
        // A call starts and ends without a word from the browser. It is
        // asked before it stops, and while one keeps it running.
        var heardAgainAt: Long? = null
        if (browser != null && a.level < Level.SLICED) {
            if (decision.level >= Level.SLICED && now - browser.heardAt > HEARD_MS) {
                val waited = now - a.lookedAt
                if (waited > GIVE_UP_MS) look(a, browser, now)
                if (waited > GIVE_UP_MS || waited < LOOK_AGAIN_MS) {
                    decision = PowerPolicy.Decision(Level.NORMAL, a.lookedAt + LOOK_AGAIN_MS)
                }
            } else if (used && a.windows.any { !it.visible }) {
                if (now - browser.heardAt >= BUSY_CHECK_MS) look(a, browser, now)
                heardAgainAt = maxOf(browser.heardAt + BUSY_CHECK_MS, a.lookedAt + LOOK_AGAIN_MS)
            }
        }

        var pagesAt: Long? = null
        if (report != null && decision.level != Level.CLOSED) {
            pagesAt = stepParts(a, browser, report, decision.level, now)
            // Closing one takes the whole browser.
            if (a.parts.values.any { it.closing }) decision = PowerPolicy.Decision(Level.NORMAL, decision.recheckAt)
        }
        if (decision.level != Level.CLOSED) {
            a.closeDueAt = 0L
            if (report == null) {
                setLevel(a, decision.level)
            } else {
                // Those that stand still are known before the others go on.
                val levels = pageLevels(a, browser, report, now)
                stopPages(a, levels, decision.level)
                setLevel(a, decision.level)
                slowPages(a, levels, decision.level)
                for (p in a.parts.values) if (p.closing && p.closeDueAt != 0L) askToClose(a, p)
                pagesAt = listOfNotNull(pagesAt, levels.recheckAt).minOrNull()
            }
            return listOfNotNull(
                pagesAt,
                heardAgainAt,
                decision.recheckAt,
                a.busyUntil.takeIf { it > now },
                a.sliceCheckAt.takeIf { decision.level == Level.SLICED },
                a.askDeviceAt.takeIf { it > 0L },
                a.leftoverCheckAt.takeIf { a.windowless && it > now },
            ).minOrNull()?.minus(now)
        }
        val uptime = SystemClock.uptimeMillis()
        if (a.closeDueAt == 0L) a.closeDueAt = uptime
        val left = a.closeDueAt + CLOSE_ARM_MS - uptime
        if (left > 0) return left
        a.closeDueAt = 0L
        Log.i(TAG, "battery: closing $a")
        release(a)
        setLevel(a, Level.NORMAL)
        if (a.windowless) return end(a, Closing.TERMINATED)
        askToClose(a)
        return startClosing(a, Closing.ASKED)
    }

    /** A terminal takes what was started from it along, so it goes after the
     *  windows of that, which may have questions. */
    private fun askToClose(a: App) = a.windows.filter { !it.terminal }.ifEmpty { a.windows }.forEach(::ask)

    private fun end(a: App, how: Closing): Long {
        Log.i(TAG, "battery: ending $a (${how.name.lowercase()})")
        NativeBridge.nativeAppSignal(a.roots, a.sids, if (how == Closing.TERMINATED) TERMINATE else KILL)
        return startClosing(a, how)
    }

    private fun startClosing(a: App, step: Closing): Long {
        a.closing = step
        a.closingUntil = SystemClock.uptimeMillis() + step.waitMs
        return step.waitMs
    }

    /** [a] is still there. */
    private fun continueClosing(a: App, step: Closing): Long? {
        if (step == Closing.ASKED && !a.windowless && a.windows.all { it.terminal && !askedToClose.containsKey(it.id) }) {
            askToClose(a)
            return startClosing(a, Closing.ASKED)
        }
        val left = a.closingUntil - SystemClock.uptimeMillis()
        if (left > 0) return left
        // A sound device without its window has nothing to ask or to lose.
        val mayEnd = rulesOf(a).forceClose || (step == Closing.ASKED && a.windowless && a.soundDevice)
        if (step == Closing.KILLED || !mayEnd) {
            // Likely a question about unsaved work: it waits for the user.
            Log.i(TAG, "battery: $a didn't close")
            a.closing = null
            a.refusedClose = true
            return step(a) ?: 0L
        }
        return end(a, if (step == Closing.ASKED) Closing.TERMINATED else Closing.KILLED)
    }

    private fun setLevel(a: App, level: Level) {
        val old = a.level
        if (old == level) return
        a.level = level
        a.slicer?.cancel(false)
        a.slicer = null
        // Running again first, at full speed a moment later.
        if (old >= Level.SLICED && level != Level.PAUSED) NativeBridge.nativeAppSignal(a.roots, a.sids, RESUME)
        for (w in a.watches) runCatching { w.close() }
        a.watches = emptyList()
        if (level == Level.PAUSED) {
            // First, so that nothing slips in between.
            a.watches = watch(a)
            NativeBridge.nativeAppSignal(a.roots, a.sids, PAUSE)
            return
        }
        val throttled = level == Level.SLOW || level == Level.SLICED
        if (throttled != a.throttled) {
            a.throttled = throttled
            NativeBridge.nativeAppThrottle(a.roots, a.sids, throttled)
        }
        if (level == Level.SLICED) slice(a, run = false)
    }

    private fun slice(a: App, run: Boolean) {
        if (a.level != Level.SLICED) return
        NativeBridge.nativeAppSignal(a.roots, a.sids, if (run) RESUME else PAUSE)
        val ms = if (run) PowerPolicy.SLICE_RUN_MS else PowerPolicy.SLICE_MS - PowerPolicy.SLICE_RUN_MS
        a.slicer = executor.schedule({ slice(a, !run) }, ms, TimeUnit.MILLISECONDS)
    }

    /** Wake [a] when another program starts a second copy of it (a link for
     *  a browser) or calls it on the session bus: both wait for its answer. */
    private fun watch(a: App): List<Closeable> {
        val out = ArrayList<Closeable>()
        for (program in a.programs) {
            val observer = object : FileObserver(File(program), OPEN) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and OPEN != 0) executor.execute { wake(a) }
                }
            }
            observer.startWatching()
            out += Closeable { observer.stopWatching() }
        }
        runCatching { SessionBus.watchCalls(a.installId, a.pids) { executor.execute { wake(a) } } }
            .onFailure { Log.w(TAG, "battery: calls to $a go unnoticed", it) }
            .getOrNull()?.let { out += it }
        return out
    }

    /** Find out what [a] is made of, right before it stops running freely. */
    private fun describe(a: App, now: Long) {
        val lines = NativeBridge.nativeAppDescribe(a.roots, a.sids).orEmpty().lines()
        fun values(key: String) = lines.filter { it.startsWith("$key ") }.map { it.substring(key.length + 1) }
        a.pids = values("pid").mapNotNullTo(HashSet()) { it.toIntOrNull() }
        a.programs = values("program")
        val known = now < a.noDeviceUntil && a.noDevice.containsAll(a.pids)
        if ("pipewire" in lines && !known && (!a.soundDevice || a.askDeviceAt in 1..now)) {
            val offers = SoundDevices.offeredBy(app, a.installId, a.pids)
            // Unknown counts as one: pausing it would hang other apps' sound.
            a.soundDevice = offers ?: true
            a.askDeviceAt = if (offers == null) now + BUSY_CHECK_MS else 0L
            if (offers == false) {
                a.noDevice = a.pids
                a.noDeviceUntil = now + NO_DEVICE_MS
            }
            followSoundDevice(a, now)
        }
    }

    private fun followSoundDevice(a: App, now: Long) {
        if (!a.soundDevice) return
        a.company = a.installId in shells ||
            apps.any { it !== a && !it.soundDevice && it.windows.isNotEmpty() && it.installId == a.installId }
        if (a.company) a.hadCompany = true
        if (a.company) a.aloneSince = 0L else if (a.aloneSince == 0L) a.aloneSince = now
    }

    private fun busy(a: App): Boolean {
        val file = NativeBridge.nativeAppBusyFile(a.roots, a.sids)
        if (file != null && a.busyAt == 0L) Log.i(TAG, "battery: $a is busy with ${file.substringAfter("/rootfs")}")
        return file != null || servesX11Paste(a)
    }

    /** X11 programs paste straight from each other, unseen by TAWC: the
     *  clipboard's owner runs while another X11 program is on screen. */
    private fun servesX11Paste(a: App): Boolean =
        a.windows.any { it.x11 } && apps.any { it !== a && it.windows.any { w -> w.x11 && w.visible } } &&
            NativeBridge.nativeX11ClipboardOwner() in a.pids

    private fun limitFrameRate(w: Window, on: Boolean) {
        if (w.visible && !w.terminal) NativeBridge.setHalfFrameRate(w.id, on)
    }

    // --- The single windows of a browser ([BrowserPages]) ---

    /** Bring [App.parts] up to date with what the browser and Android say. */
    private fun followParts(a: App, pid: Int, report: BrowserReport, now: Long) {
        val sites = report.windows.mapNotNullTo(HashSet()) { w -> w.site.takeIf { it.isNotEmpty() } }
        val (web, normal) = a.windows.filter { it.pid == pid }.partition { it.entryId in sites }
        val shown = normal.filter { it.visible }.mapTo(HashSet()) { it.id }
        val ids = normal.mapTo(HashSet()) { it.id }
        // Which one it is, the browser says a moment later. One that is
        // closed may have a question first.
        if (!a.normalShown.containsAll(shown) || !ids.containsAll(a.normal)) a.normalChangedAt = now
        a.normal = ids
        a.normalShown = shown
        val onScreen = web.groupBy({ it.entryId }, { it.visible }).mapValues { true in it.value }
        val visible = BrowserPages.visible(report, onScreen, normal.size, shown.size)
        a.parts.keys.retainAll(report.windows.mapTo(HashSet()) { it.key })
        for (w in report.windows) {
            // A normal window can become a site's, and the other way round.
            val part = a.parts[w.key]?.takeIf { it.site == w.site } ?: Part(w.key, w.site).also {
                it.refusedClose = a.refusedClose
                a.parts[w.key] = it
            }
            part.visible = w.key in visible
            if (part.visible) {
                part.hiddenAt = 0L
                part.refusedClose = false
                part.forced = false
                part.closeDueAt = 0L
                part.closingUntil = 0L
            } else if (part.hiddenAt == 0L) {
                part.hiddenAt = web.filter { it.entryId == w.site }.mapNotNull { hiddenAt[it.id] }.maxOrNull() ?: now
            }
            val used = BrowserPages.inUse(report, w.key, visible)
            if (used || part.inUse) part.usedAt = now
            part.inUse = used
        }
    }

    /** Decide each window's level. [level] is what the browser itself is
     *  about to get. Returns when to look again. */
    private fun stepParts(a: App, browser: BrowserLink.Browser, report: BrowserReport, level: Level, now: Long): Long? {
        fun decide(p: Part): PowerPolicy.Decision {
            val r = rulesOf(a, p)
            val lastUse = maxOf(p.usedAt, a.busyAt)
            val changed = if (p.site.isEmpty()) a.normalChangedAt else 0L
            val unplugged = if (r.onlyOnBattery) unpluggedAt else 0L
            val idleSince = maxOf(maxOf(p.hiddenAt, changed), unplugged, lastUse)
            val state = PowerPolicy.State(
                visible = p.visible,
                // It could be the shared one. A download may come out of a page.
                inUse = p.inUse || sharing || now < a.busyUntil,
                idleSince = idleSince,
                settleMs = if (p.usedAt > 0 && idleSince == p.usedAt) PowerPolicy.AFTER_USE_MS else PowerPolicy.SETTLE_MS,
                refusedClose = p.refusedClose,
            )
            val decision = PowerPolicy.decide(r, charging, state, now)
            // Each window's time in the background goes on meanwhile.
            return if (decision.level >= Level.SLICED && now < a.pagesRunUntil) {
                PowerPolicy.Decision(Level.NORMAL, a.pagesRunUntil)
            } else {
                decision
            }
        }
        var all = a.parts.values.associateWith(::decide)
        // The same question as for a whole app, before the first page stops.
        val stops = all.any { (p, d) -> d.level >= Level.SLICED && p.level < Level.SLICED && !p.closing }
        if (stops && level < Level.SLICED && busy(a)) {
            a.busyAt = now
            a.busyUntil = now + BUSY_CHECK_MS
            all = a.parts.values.associateWith(::decide)
        }
        val uptime = SystemClock.uptimeMillis()
        val waits = ArrayList<Long>()
        for ((p, d) in all) {
            d.recheckAt?.let { waits += it }
            if (p.closing) {
                continuePartClosing(a, browser, p, uptime)
            } else if (d.level == Level.CLOSED && p.site.isNotEmpty() && a.windows.any { it.entryId == p.site }) {
                if (p.closeDueAt == 0L) p.closeDueAt = uptime
                p.level = Level.PAUSED
                if (uptime >= p.closeDueAt + CLOSE_ARM_MS) {
                    Log.i(TAG, "battery: closing ${p.site}")
                    // [askToClose] follows once it runs again.
                    p.level = Level.NORMAL
                    p.closingUntil = uptime + CLOSE_WAIT_MS
                } else {
                    waits += now + p.closeDueAt + CLOSE_ARM_MS - uptime
                }
            } else {
                // A normal window's tabs would be lost: it closes only with all others.
                p.closeDueAt = 0L
                p.level = minOf(d.level, Level.PAUSED)
            }
            if (p.closing) waits += now + (p.closingUntil - uptime).coerceAtLeast(0)
        }
        if (now < a.busyUntil) waits += a.busyUntil
        return waits.minOrNull()
    }

    private fun askToClose(a: App, p: Part) {
        p.closeDueAt = 0L
        a.windows.filter { it.entryId == p.site }.forEach(::ask)
    }

    /** [p] was asked to close and is still there. */
    private fun continuePartClosing(a: App, browser: BrowserLink.Browser, p: Part, uptime: Long) {
        if (uptime < p.closingUntil) return
        if (!p.forced && rulesOf(a, p).forceClose) {
            p.forced = true
            p.closingUntil = uptime + TERMINATE_WAIT_MS
            browser.close(p.key)
            return
        }
        Log.i(TAG, "battery: ${p.site} didn't close")
        p.closingUntil = 0L
        p.refusedClose = true
        p.level = Level.PAUSED
    }

    /** By process; [recheckAt]: when to look again, if time matters. */
    private class PageLevels(val of: Map<Int, Level>, val recheckAt: Long?) {
        fun at(vararg levels: Level) = of.filterValues { it in levels }.keys
    }

    private fun look(a: App, browser: BrowserLink.Browser, now: Long) {
        if (now - a.lookedAt < LOOK_AGAIN_MS) return
        a.lookedAt = now
        browser.look()
    }

    /** The level of each page process, as far as it may have it now. */
    private fun pageLevels(a: App, browser: BrowserLink.Browser, report: BrowserReport, now: Long): PageLevels {
        val levels = BrowserPages.processes(report, a.parts.mapValues { it.value.level }).toMutableMap()
        a.sounding.keys.retainAll(levels.keys)
        // Then nothing played for a while.
        if (a.level >= Level.SLICED) a.sounding.clear()
        val stands = a.stopped + a.sliced
        val new = levels.filter { (pid, level) -> level >= Level.SLICED && pid !in stands && (a.sounding[pid] ?: 0L) <= now }.keys
        var recheckAt: Long? = null
        // A browser that stands still itself neither answers nor changes anything.
        if (new.isNotEmpty() && a.level < Level.SLICED) {
            if (now - browser.heardAt > HEARD_MS) {
                look(a, browser, now)
                for (pid in new) levels[pid] = Level.NORMAL
                recheckAt = a.lookedAt + LOOK_AGAIN_MS
            } else {
                val playing = NativeBridge.nativePagesWithSound(new.toIntArray()) ?: IntArray(0)
                for (pid in new) if (pid in playing) a.sounding[pid] = now + BUSY_CHECK_MS else a.sounding.remove(pid)
            }
        }
        // Stopped, it would stop the sound of all other pages.
        for (pid in a.sounding.keys) if (levels.getValue(pid) > Level.SLOW) levels[pid] = Level.SLOW
        a.sounding.values.filter { it > now }.minOrNull()?.let { recheckAt = minOf(it, recheckAt ?: it) }
        return PageLevels(levels, recheckAt)
    }

    /** [level]: the browser's, from now on. */
    private fun stopPages(a: App, levels: PageLevels, level: Level) {
        // All of it stands still, and is sorted out again when it goes on.
        if (level == Level.PAUSED) return stopPageTimer(a)
        val stopped = levels.at(Level.PAUSED)
        // Those run in the browser's slices, if it has any.
        val sliced = if (level < Level.SLICED) levels.at(Level.SLICED) else emptySet()
        if (stopped == a.stopped && sliced == a.sliced && (a.pageTimer != null || stopped.isEmpty() && sliced.isEmpty())) return
        stopPageTimer(a)
        if (stopped + sliced != a.stopped + a.sliced || a.level >= Level.SLICED) {
            holdPages(a, stopped + sliced)
        }
        // Counted anew for others.
        if (stopped + sliced != a.stopped + a.sliced) {
            a.held = 0L
            a.behind = false
        }
        a.stopped = stopped
        a.sliced = sliced
        if (a.breathAt == 0L) a.breathAt = SystemClock.uptimeMillis() + BREATH_MS
        planBreath(a)
    }

    private fun endOutgoing(a: App) {
        if (a.outgoing.isEmpty()) return
        a.outgoing.clear()
        holdPages(a)
    }

    private fun holdPages(a: App, still: Set<Int> = a.stopped + a.sliced) {
        val all = a.outgoing.values.fold(still) { pids, more -> pids + more }
        NativeBridge.nativePagesHold(a.roots, a.sids, all.toIntArray())
    }

    private fun slowPages(a: App, levels: PageLevels, level: Level) {
        val slowed = if (level == Level.NORMAL) levels.at(Level.SLOW, Level.SLICED) else emptySet()
        if (slowed == a.slowed) return
        val faster = if (level == Level.NORMAL) a.slowed - slowed else emptySet()
        if (faster.isNotEmpty()) NativeBridge.nativePagesThrottle(a.roots, a.sids, faster.toIntArray(), false)
        val slower = slowed - a.slowed
        if (slower.isNotEmpty()) NativeBridge.nativePagesThrottle(a.roots, a.sids, slower.toIntArray(), true)
        a.slowed = slowed
    }

    private fun planBreath(a: App) {
        val ms = when {
            a.sliced.isNotEmpty() -> PowerPolicy.SLICE_MS - PowerPolicy.SLICE_RUN_MS
            a.stopped.isNotEmpty() -> (a.breathAt - SystemClock.uptimeMillis()).coerceIn(0, PILE_CHECK_MS)
            else -> return
        }
        if (a.held == 0L) a.held = heldMemory(a)
        a.pageTimer = executor.schedule({ breathe(a) }, if (a.behind) BEHIND_MS else ms, TimeUnit.MILLISECONDS)
    }

    /** What waits for a page is first in the browser's hands, then in its own. */
    private fun heldMemory(a: App, closely: Boolean = false): Long {
        val pids = a.roots + a.stopped + a.sliced
        val roughly = NativeBridge.nativeHeldMemory(pids, false)
        // Counting a browser's open files takes 20 ms.
        if (closely || a.held == 0L || abs(roughly - a.heldRoughly) > LOOK_BYTES) {
            a.heldRoughly = roughly
            a.heldNow = NativeBridge.nativeHeldMemory(pids, true)
        }
        return a.heldNow
    }

    private fun breathe(a: App) {
        val now = SystemClock.uptimeMillis()
        val held = heldMemory(a)
        a.held = minOf(a.held, held)
        if (held - a.held > PILE_BYTES) {
            a.breathAt = now
            a.catchUpUntil = now + CATCH_UP_MS
            a.heldMost = held
        } else {
            a.behind = false
        }
        val all = now >= a.breathAt
        a.breathing = if (all) a.sliced + a.stopped else a.sliced
        if (all) a.breathAt = now + BREATH_MS
        if (a.breathing.isEmpty()) return planBreath(a)
        NativeBridge.nativePagesBreathe(a.breathing.toIntArray(), true)
        a.pageTimer = executor.schedule({ endBreath(a) }, PowerPolicy.SLICE_RUN_MS, TimeUnit.MILLISECONDS)
    }

    private fun endBreath(a: App) {
        val catchingUp = a.catchUpUntil != 0L
        val busy = catchingUp && NativeBridge.nativePagesBusy(a.breathing.toIntArray())
        if (busy && SystemClock.uptimeMillis() < a.catchUpUntil) {
            a.pageTimer = executor.schedule({ endBreath(a) }, CATCH_UP_LOOK_MS, TimeUnit.MILLISECONDS)
            return
        }
        // Did one of them start a sound stream? It must not stop then.
        val playing = if (AudioBridge.playing) NativeBridge.nativePagesWithSound(a.breathing.toIntArray()) else null
        if (playing == null || playing.isEmpty()) {
            stopPageTimer(a)
            if (catchingUp) {
                // Busy without getting anywhere: it was the browser that grew.
                a.behind = busy && heldMemory(a, closely = true) < a.heldMost - (a.heldMost - a.held) / 4
                if (!a.behind) a.held = 0L
            }
            return planBreath(a)
        }
        val now = SystemClock.elapsedRealtime()
        for (pid in playing) a.sounding[pid] = now + BUSY_CHECK_MS
        step(a)?.let(::recheckIn)
    }

    private fun stopPageTimer(a: App) {
        a.pageTimer?.cancel(false)
        a.pageTimer = null
        if (a.breathing.isNotEmpty()) NativeBridge.nativePagesBreathe(a.breathing.toIntArray(), false)
        a.breathing = emptySet()
        a.catchUpUntil = 0L
    }

    /** [a] is one thing again: its pages do what all of it does. */
    private fun release(a: App) {
        if (a.parts.isEmpty()) return
        a.parts.clear()
        a.sounding.clear()
        a.normal = emptySet()
        a.normalShown = emptySet()
        stopPageTimer(a)
        if (a.stopped.isNotEmpty() || a.sliced.isNotEmpty()) holdPages(a, emptySet())
        a.stopped = emptySet()
        a.sliced = emptySet()
        if (a.slowed.isNotEmpty() && !a.throttled) {
            NativeBridge.nativePagesThrottle(a.roots, a.sids, a.slowed.toIntArray(), false)
        }
        a.slowed = emptySet()
    }

    private fun supported(installId: String) = supported.getOrPut(installId) {
        InstallationStore(app).load(installId)?.method == TawcrootMethod.KEY
    }

    private fun rulesOf(a: App): BatteryRules {
        if (a.parts.isEmpty()) return rulesOf(a.installId, a.windows)
        // Each window has its own rules, normal ones have them together; here
        // is what the browser itself has to do for all.
        fun lightest(windows: List<Window>): BatteryRules {
            val (sites, normal) = windows.partition { w -> a.parts.values.any { it.site == w.entryId } }
            val all = sites.map { rulesOf(it.entryId, a.installId).rules }
            return BatteryRules.lightest(if (normal.isEmpty()) all else all + rulesOf(a.installId, normal))
        }
        val all = lightest(a.windows)
        return if (a.visible) all.copy(foreground = lightest(a.windows.filter { it.visible }).foreground) else all
    }

    private fun rulesOf(a: App, p: Part): BatteryRules {
        if (p.site.isNotEmpty()) return rulesOf(p.site, a.installId).rules
        return rulesOf(a.installId, a.windows.filter { w -> a.parts.values.none { it.site == w.entryId } })
    }

    /** Of windows that are one thing: the lightest, of those with choices of their own if there are any. */
    private fun rulesOf(installId: String, windows: List<Window>): BatteryRules {
        val all = windows.map { it.entryId }.distinct().map { rulesOf(it, installId) }
        return BatteryRules.lightest(all.filter { it.own }.ifEmpty { all }.map { it.rules })
    }

    private fun rulesOf(entryId: String, installId: String): Rules = rules.getOrPut(installId to entryId) {
        val inst = InstallationStore(app).load(installId)
        val store = LauncherStore(app).load(installId)
        val entry = LauncherStore(app).fields(installId, entryId)
        val followed = inst?.let { WebApps.followed(app, it, entryId) }
        val terminal = BatterySettings.TERMINAL.takeIf { LauncherEntry.Builtin.TERM.id.let { it == entryId || it == followed } }
        val above = followed?.let { store?.fields(it)?.battery }
        Rules(entry?.battery != null, BatteryRules.of(entry?.battery, above, terminal, inst?.battery), entry?.web)
    }
}
