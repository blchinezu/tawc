package me.phie.tawc.apps

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.termux.terminal.TerminalSession
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.session.SessionWake
import me.phie.tawc.terminal.TerminalSessions
import java.io.File

/**
 * Install apps runs in progress, one per distro: the terminal tab
 * running run.sh. While one runs the phone stays awake
 * ([SessionWake.hold]); it ends when run.sh is done (its done file
 * appears) or the tab goes away. Main thread only.
 */
object AppInstallRuns {
    private const val POLL_MS = 3_000L

    private class Run(val distroId: String, val session: TerminalSession, val done: File)

    private val runs = HashMap<String, Run>()
    private val handler = Handler(Looper.getMainLooper())
    private val poll = Runnable { check() }

    /** Clear [distroId]'s done marker before a new run starts. */
    fun prepare(context: Context, distroId: String) {
        File(InstallationStore(context).rootfsDir(distroId), AppCatalog.DONE_FILE).delete()
    }

    /** [session] in [distroId] runs an install. */
    fun started(context: Context, distroId: String, session: TerminalSession) {
        runs[distroId]?.let { end(it) }
        val run = Run(distroId, session, File(InstallationStore(context).rootfsDir(distroId), AppCatalog.DONE_FILE))
        runs[distroId] = run
        SessionWake.hold(run)
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, POLL_MS)
    }

    /** [distroId]'s running install tab, or null. */
    fun running(distroId: String): TerminalSession? {
        val run = runs[distroId] ?: return null
        if (finished(run)) {
            end(run)
            return null
        }
        return run.session
    }

    private fun finished(run: Run): Boolean =
        run.done.exists() || !run.session.isRunning ||
            TerminalSessions.list(run.distroId).none { it === run.session }

    private fun end(run: Run) {
        if (runs[run.distroId] === run) runs.remove(run.distroId)
        SessionWake.release(run)
    }

    private fun check() {
        for (run in runs.values.toList()) if (finished(run)) end(run)
        if (runs.isNotEmpty()) handler.postDelayed(poll, POLL_MS)
    }
}
