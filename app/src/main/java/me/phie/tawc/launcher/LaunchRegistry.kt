package me.phie.tawc.launcher

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.PointerEmulation
import me.phie.tawc.Screen
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.SwipedWindows
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** Where a GUI launch from [EntryLauncher] is (notes/launcher.md, "Launch splash"). */
sealed interface LaunchState {
    /** Splash up, waiting for the window. */
    data object Waiting : LaunchState

    /** Exited 0 with nothing left in its session: likely handed off to a
     *  running instance. Still the splash, for a short grace period. */
    data object Handoff : LaunchState

    /** No window yet after the timeout; the program still runs. */
    data object TimedOut : LaunchState

    /** Exited without a window. */
    data class Exited(val code: Int) : LaunchState

    /** The program couldn't be started. */
    data class Failed(val message: String) : LaunchState

    /** Handoff grace ran out: close quietly with a toast. */
    data object Quit : LaunchState

    /** No host could be reserved: close the splash; the window opens in
     *  its own Activity as without a splash. */
    data object Detached : LaunchState

    /** A window was assigned to the splash task; waiting for its first frame. */
    data object Matched : LaunchState

    /** The window is on screen and the splash gone. */
    data object Shown : LaunchState

    /** The window closed soon after it showed: splash back up while the
     *  exit code decides between the log ([Exited]) and [Closed]. */
    data object Closing : LaunchState

    /** Closed cleanly after [Closing]: close the task. */
    data object Closed : LaunchState
}

sealed interface LaunchEvent {
    /** [sessionAlive]: other processes of the launch's session still run. */
    data class Exited(val code: Int, val sessionAlive: Boolean) : LaunchEvent
    data class Failed(val message: String) : LaunchEvent
    data object Detached : LaunchEvent
    data object TimeoutOver : LaunchEvent
    data object GraceOver : LaunchEvent
    data object Matched : LaunchEvent
    data object Shown : LaunchEvent
    /** The host's window went away; [early]: within [LaunchRegistry.CRASH_WINDOW_MS]
     *  of matching. [exitCode]: the program's, if it already exited. */
    data class WindowClosed(val early: Boolean, val exitCode: Int?) : LaunchEvent
    data object ClosingOver : LaunchEvent
    /** Its distro is closed on purpose: however the program ends, it didn't fail. */
    data object Ended : LaunchEvent
}

/** The launch state machine. Pure; [LaunchRegistry] runs its timers. */
internal fun reduce(state: LaunchState, event: LaunchEvent): LaunchState {
    val showingLog = state is LaunchState.TimedOut || state is LaunchState.Exited || state is LaunchState.Failed
    val waiting = state == LaunchState.Waiting || state == LaunchState.Handoff
    return when (event) {
        is LaunchEvent.Exited -> when {
            state == LaunchState.Closing -> if (event.code != 0) LaunchState.Exited(event.code) else LaunchState.Closed
            // A launcher script that backgrounds the real program exits 0
            // with the program still in its session: keep waiting.
            event.code == 0 && event.sessionAlive &&
                (state == LaunchState.Waiting || state == LaunchState.TimedOut) -> state
            state == LaunchState.Waiting && event.code == 0 -> LaunchState.Handoff
            state == LaunchState.Waiting || state == LaunchState.TimedOut -> LaunchState.Exited(event.code)
            else -> state
        }
        is LaunchEvent.Failed -> if (waiting || state == LaunchState.TimedOut) LaunchState.Failed(event.message) else state
        LaunchEvent.Detached -> if (state == LaunchState.Waiting) LaunchState.Detached else state
        LaunchEvent.TimeoutOver -> if (state == LaunchState.Waiting) LaunchState.TimedOut else state
        LaunchEvent.GraceOver -> if (state == LaunchState.Handoff) LaunchState.Quit else state
        LaunchEvent.Matched -> if (waiting || showingLog) LaunchState.Matched else state
        LaunchEvent.Shown -> if (waiting || showingLog || state == LaunchState.Matched) LaunchState.Shown else state
        is LaunchEvent.WindowClosed -> when {
            !event.early || (state != LaunchState.Matched && state != LaunchState.Shown) -> state
            event.exitCode == null -> LaunchState.Closing
            event.exitCode != 0 -> LaunchState.Exited(event.exitCode)
            else -> LaunchState.Closed
        }
        LaunchEvent.ClosingOver -> if (state == LaunchState.Closing) LaunchState.Closed else state
        LaunchEvent.Ended -> if (waiting || showingLog || state == LaunchState.Closing) LaunchState.Closed else state
    }
}

/** One GUI launch: its splash's content, state and captured output. */
class Launch internal constructor(
    /** Also the splash host's `ActivityId`. */
    val id: String,
    val installId: String,
    val desktopId: String,
    val name: String,
    val iconPath: String,
    val terminal: Boolean,
    graphics: Lazy<GraphicsChoice?>,
    chromium: Lazy<Boolean>,
    internal val timeoutMs: Long,
    /** What touch does where that isn't the app-wide choice, handed to the compositor at [LaunchRegistry.reserve]. */
    val pointerEmulation: PointerEmulation? = null,
    /** How the window starts; [StartFullscreen.APP] goes to the compositor
     *  at [LaunchRegistry.reserve], [StartFullscreen.BARS] is the splash
     *  task's own. */
    val fullscreen: StartFullscreen? = null,
    /** The link a browser was started for ([DefaultBrowser]), or null. */
    val link: String? = null,
    /** Its "Show the keyboard at start" ([me.phie.tawc.levels.RunChoices.keyboardAtStart]). */
    val keyboardAtStart: Boolean = false,
    scale: Lazy<WindowScale> = lazyOf(WindowScale.DEFAULT),
    /** The display its splash was started on. */
    val screen: Screen = Screens.main(),
    /** A website: what runs is its browser, which has other windows too. */
    val site: Boolean = false,
    /** It starts KeePassXC, whose window asks for saved databases ([me.phie.tawc.keepass.KeePassWindow]). */
    val databases: Boolean = false,
) {
    // Read from files, so [EntryLauncher] has them read off the main
    // thread; whoever needs one before that is done waits for it.
    /** The entry's Graphics choice at launch ([EntryLauncher.choiceFor]), or null. */
    val graphics: GraphicsChoice? by graphics
    /** Whether the launcher took the program for Chromium-family. */
    val chromium: Boolean by chromium
    val scale: WindowScale by scale
    /** The store writes its [name] and [iconPath] are as new as ([LauncherStore.writes]). */
    val storeWrites: Int = LauncherStore.writes.value

    private val _state = MutableStateFlow<LaunchState>(LaunchState.Waiting)
    val state: StateFlow<LaunchState> = _state

    /** Bumped on every captured line; read the text with [logText]. */
    private val _logVersion = MutableStateFlow(0L)
    val logVersion: StateFlow<Long> = _logVersion

    private val log = ArrayDeque<String>()
    private var logBytes = 0

    /** The splash Activity came up. */
    @Volatile var attached = false
    /** The splash's Android task, for tests; -1 until it is up. */
    @Volatile var taskId = -1

    internal var reserved = false
    internal var released = false
    /** The user swiped the splash away. */
    @Volatile internal var swiped = false
    internal var timer: Job? = null
    /** Main thread only. See [LaunchEvent.Ended]. */
    internal var ended = false
    /** Main thread only. */
    internal var exitCode: Int? = null
    /** Uptime of the window match; 0 before. */
    @Volatile internal var matchedAt = 0L

    /** Its window isn't there yet, and opens in an Activity of its own
     *  should the splash close now. */
    val windowComes: Boolean
        get() = when (state.value) {
            LaunchState.Waiting, LaunchState.Handoff, LaunchState.TimedOut, LaunchState.Detached -> true
            else -> false
        }

    internal fun setState(state: LaunchState) {
        _state.value = state
    }

    /** One line of the program's stdout/stderr. Kept until
     *  [LaunchRegistry.CRASH_WINDOW_MS] after a window matches, in case
     *  it closes again at once; after that drained and dropped. */
    fun appendLog(line: String) {
        if (released) return
        val s = _state.value
        if ((s == LaunchState.Matched || s == LaunchState.Shown) &&
            SystemClock.uptimeMillis() - matchedAt > LaunchRegistry.CRASH_WINDOW_MS
        ) {
            dropLog()
            return
        }
        synchronized(log) {
            log.addLast(line)
            logBytes += line.length + 1
            while (log.size > LOG_MAX_LINES || logBytes > LOG_MAX_BYTES) {
                logBytes -= log.removeFirst().length + 1
            }
        }
        _logVersion.value++
    }

    fun logText(): String = synchronized(log) { log.joinToString("\n") }

    internal fun dropLog() = synchronized(log) {
        log.clear()
        logBytes = 0
    }

    private companion object {
        const val LOG_MAX_LINES = 1000
        const val LOG_MAX_BYTES = 128 * 1024
    }
}

/**
 * Process-wide GUI launches by id, so the splash ([me.phie.tawc.compositor.CompositorActivity]
 * in launch mode) can find its record, and timers outlive configuration
 * changes. A record lives until its splash Activity is closed ([release]).
 */
object LaunchRegistry {
    private const val TAG = "tawc-launcher"

    /** No window by then: show the log. */
    const val DEFAULT_TIMEOUT_MS = 20_000L
    /** Exit 0 with no window: wait this long for a handed-off one. */
    private const val GRACE_MS = 5_000L
    private const val RUNNING_WAIT_MS = 5_000L
    /** A window closing this soon after matching may be a crash: wait
     *  for the exit code and show the log if it isn't 0. */
    const val CRASH_WINDOW_MS = 10_000L
    /** [LaunchState.Closing]: how long to wait for that exit code. */
    private const val CLOSING_WAIT_MS = 3_000L

    private val launches = ConcurrentHashMap<String, Launch>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun get(id: String): Launch? = launches[id]

    /** Every launch whose splash task is still open. */
    fun all(): List<Launch> = launches.values.toList()

    fun create(
        installId: String,
        desktopId: String,
        name: String,
        iconPath: String,
        terminal: Boolean,
        graphics: Lazy<GraphicsChoice?>,
        chromium: Lazy<Boolean>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        pointerEmulation: PointerEmulation? = null,
        fullscreen: StartFullscreen? = null,
        link: String? = null,
        keyboardAtStart: Boolean = false,
        scale: Lazy<WindowScale> = lazyOf(WindowScale.DEFAULT),
        screen: Screen = Screens.main(),
        site: Boolean = false,
        databases: Boolean = false,
    ): Launch {
        val id = "launch-%016x".format(Random.nextLong())
        val launch = Launch(
            id, installId, desktopId, name, iconPath, terminal, graphics, chromium, timeoutMs, pointerEmulation,
            fullscreen, link, keyboardAtStart, scale, screen, site, databases,
        )
        launches[id] = launch
        scope.launch { schedule(launch, LaunchState.Waiting) }
        return launch
    }

    /** Feed [event] to [id]'s state machine. Any thread. */
    fun dispatch(id: String, event: LaunchEvent) {
        scope.launch { launches[id]?.let { apply(it, event) } }
    }

    /**
     * [installId]'s programs (null: every distro's) are about to be ended,
     * so none of them is reported as failed. Any thread.
     */
    fun ending(installId: String?) {
        scope.launch {
            for (launch in launches.values) {
                if (installId != null && launch.installId != installId) continue
                launch.ended = true
                apply(launch, LaunchEvent.Ended)
            }
        }
    }

    /**
     * The splash host's window went away and the compositor wants the
     * task finished. True if the splash takes over closing it: soon after
     * the window showed, the exit code decides whether the log comes back
     * up instead. Main thread.
     */
    fun windowClosed(id: String): Boolean {
        val launch = launches[id] ?: return false
        val early = !launch.ended && launch.matchedAt != 0L &&
            SystemClock.uptimeMillis() - launch.matchedAt <= CRASH_WINDOW_MS
        return apply(launch, LaunchEvent.WindowClosed(early, launch.exitCode))
    }

    /** Main thread. Whether the state changed. */
    private fun apply(launch: Launch, event: LaunchEvent): Boolean {
        if (event is LaunchEvent.Exited) launch.exitCode = event.code
        val old = launch.state.value
        val new = reduce(old, event)
        if (new == old) return false
        if (launch.matchedAt == 0L && (new == LaunchState.Matched || new == LaunchState.Shown)) {
            launch.matchedAt = SystemClock.uptimeMillis()
        }
        launch.setState(new)
        schedule(launch, new)
        return true
    }

    private fun schedule(launch: Launch, state: LaunchState) {
        launch.timer?.cancel()
        val (delayMs, event) = when (state) {
            LaunchState.Waiting -> launch.timeoutMs to LaunchEvent.TimeoutOver
            LaunchState.Handoff -> GRACE_MS to LaunchEvent.GraceOver
            LaunchState.Closing -> CLOSING_WAIT_MS to LaunchEvent.ClosingOver
            else -> return
        }
        launch.timer = scope.launch {
            delay(delayMs)
            dispatch(launch.id, event)
        }
    }

    /**
     * Reserve the splash host for [launch]'s first window, starting the
     * compositor if needed. Blocks; call off the main thread. Returns the
     * activation token for the program, or null if no reservation could
     * be made (or the splash is already gone).
     */
    fun reserve(context: Context, launch: Launch): String? {
        CompositorService.ensureActivation(context)
        repeat(3) { attempt ->
            if (launch.released) return null
            // It was on its way out (idle), which takes a moment.
            if (attempt > 0) Thread.sleep(50)
            CompositorService.ensureRunning(context)
            val deadline = SystemClock.uptimeMillis() + RUNNING_WAIT_MS
            while (!NativeBridge.nativeIsCompositorRunning() && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(2)
            }
            // The automatic one may have changed since the compositor started.
            NativeBridge.nativeSetOutputScale(Settings.outputScale)
            val token = NativeBridge.nativeReserveLaunchHost(
                launch.id,
                launch.desktopId,
                launch.pointerEmulation?.ordinal ?: -1,
                launch.site,
                launch.fullscreen == StartFullscreen.APP,
                launch.scale.ownGuiOn(launch.screen),
                launch.scale.resolutionOn(launch.screen),
            )
            if (token != null) {
                val releasedMeanwhile = synchronized(launch) {
                    launch.reserved = true
                    launch.released
                }
                if (releasedMeanwhile) {
                    NativeBridge.nativeReleaseLaunchHost(launch.id, swiped = false)
                    return null
                }
                return token
            }
        }
        Log.w(TAG, "launch ${launch.id}: no host reserved")
        return null
    }

    /** The splash Activity closed: drop the record and the reservation.
     *  The program keeps running; [swiped] away before its window came, it
     *  isn't started any more, or that window is closed when it comes. */
    fun release(id: String, swiped: Boolean = false) {
        val launch = launches.remove(id) ?: return
        val reserved = synchronized(launch) {
            launch.swiped = swiped && launch.matchedAt == 0L
            launch.released = true
            launch.reserved
        }
        launch.timer?.cancel()
        launch.dropLog()
        if (launch.swiped) SwipedWindows.splashClosed(launch)
        if (reserved) NativeBridge.nativeReleaseLaunchHost(id, launch.swiped)
    }

    /** Whether any process is still in session [sid]. */
    fun sessionAlive(sid: Int): Boolean {
        val procs = File("/proc").listFiles() ?: return false
        return procs.any { dir ->
            dir.name.all(Char::isDigit) && runCatching {
                val stat = File(dir, "stat").readText()
                // comm may hold spaces and parens; the session is 4th after it.
                stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')[3].toInt() == sid
            }.getOrDefault(false)
        }
    }
}
