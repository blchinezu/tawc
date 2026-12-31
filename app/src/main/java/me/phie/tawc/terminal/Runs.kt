package me.phie.tawc.terminal

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionWake
import me.phie.tawc.sync.SyncEngine

/**
 * One install, update or removal of programs in a distro: a terminal without
 * a window. Running lists it, and its page shows what it prints and takes
 * answers (notes/terminal.md "Runs").
 */
internal class Run(val id: Int, val installId: String, val kind: Kind, val label: String) {
    enum class Kind { INSTALL, UPDATE, REMOVE, OTHER }

    lateinit var session: TerminalSession

    /** What it ended with; null while it runs. */
    @Volatile var code: Int? = null

    val isRunning: Boolean get() = code == null

    /** Uptime of its last output or key. */
    @Volatile var usedAt = SystemClock.uptimeMillis()

    /** Read off its screen. Main thread. */
    fun progress(): RunProgress {
        val emulator = session.emulator ?: return RunProgress()
        return RunProgress.of(ScreenLines.above(emulator, LINES) + ScreenLines.atCursor(emulator) + ScreenLines.last(emulator))
    }

    private companion object {
        const val LINES = 60
    }
}

/**
 * The [Run]s of all distros. They go on while nothing shows them, and also
 * when TAWC's home is swiped away: a package manager that is cut off leaves
 * half-installed packages. Main thread only; [all] can be read from any.
 */
internal object Runs {
    /** An install that stands still for this long, at a question for example, doesn't keep the phone awake. */
    private const val STILL_MS = 5 * 60_000L

    private val state = MutableStateFlow<List<Run>>(emptyList())

    /** Those that run, and those that ended and weren't looked at since. */
    val all: StateFlow<List<Run>> get() = state

    private var last = 0
    private val handler = Handler(Looper.getMainLooper())
    private val watch = Runnable { followWake() }

    fun get(id: Int): Run? = state.value.firstOrNull { it.id == id }

    fun of(session: TerminalSession): Run? = state.value.firstOrNull { it.session === session }

    /** The one that changes programs in [installId] now: two package managers at once don't work. */
    fun running(installId: String): Run? = state.value.firstOrNull { it.installId == installId && it.isRunning && it.kind != Run.Kind.OTHER }

    /**
     * Starts [exec] in [installId]. Null: it couldn't be started, and the user
     * was told. With an install or update running there, that one is given back.
     */
    fun start(context: Context, installId: String, kind: Run.Kind, label: String, exec: String): Run? {
        if (kind != Run.Kind.OTHER) running(installId)?.let { return it }
        val inst = InstallationStore(context).load(installId) ?: return null
        val method = InstallationMethod.forKey(context, inst.method) as? TawcrootMethod ?: return null
        val run = Run(++last, installId, kind, label)
        run.session = TerminalPane.newSession(context, installId, method, TerminalPane.CommandTab(exec, label, held = false), Client(installId)) ?: return null
        // Started now, not when something shows it; its page gives it its real size.
        run.session.updateSize(COLUMNS, ROWS, 12, 24)
        TerminalSessions.add(installId, run.session, Reason.Command(label, installId))
        state.value += run
        followWake()
        return run
    }

    /** For a session of a [Run] that no page shows. */
    class Client(id: String) : DetachedTerminalClient(id) {
        override fun onTextChanged(changedSession: TerminalSession) = output(changedSession)

        override fun onSessionFinished(finishedSession: TerminalSession) = ended(finishedSession)
    }

    /** [session] wrote something, or got a key. */
    fun output(session: TerminalSession) {
        val run = of(session) ?: return
        val still = SystemClock.uptimeMillis() - run.usedAt > STILL_MS
        run.usedAt = SystemClock.uptimeMillis()
        if (still) followWake()
    }

    /** The program in [session] ended. Its output stays until [forget]. */
    fun ended(session: TerminalSession) {
        val run = of(session) ?: return
        run.code = session.exitStatus
        TerminalSessions.remove(run.installId, session)
        state.value = state.value.toList()
        changes.value++
        followWake()
        // Packages came or went.
        SyncEngine.kick()
    }

    /** Counts what ended: programs may have come or gone. */
    val changes = MutableStateFlow(0)

    /** The user has seen how it ended, or stops it. */
    fun forget(run: Run) {
        if (run.isRunning) TerminalSessions.hangUp(listOf(run.session))
        state.value = state.value.filter { it !== run }
        followWake()
    }

    /** The distro is gone. */
    fun forgetDistro(installId: String) {
        for (run in state.value) if (run.installId == installId) forget(run)
    }

    /** Whether one keeps the phone awake now. */
    private var holding = false

    private fun followWake() {
        handler.removeCallbacks(watch)
        val now = SystemClock.uptimeMillis()
        val busy = state.value.filter { it.isRunning && now - it.usedAt <= STILL_MS }
        if (busy.isNotEmpty()) {
            if (!holding) SessionWake.hold(this)
            handler.postDelayed(watch, STILL_MS + 1000 - (now - busy.maxOf { it.usedAt }))
        } else if (holding) {
            SessionWake.release(this)
        }
        holding = busy.isNotEmpty()
    }

    private const val COLUMNS = 90
    private const val ROWS = 40
}
