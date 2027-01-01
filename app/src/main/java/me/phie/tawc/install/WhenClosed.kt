package me.phie.tawc.install

import android.app.Activity
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.session.DistroClose
import me.phie.tawc.ui.ask

/**
 * Changes to what a distro's programs see of their files: a program goes on
 * with the binds it was started with, so nothing may run meanwhile.
 * [question] says why, with the names of what runs; [gone] when the distro
 * can't be changed any more.
 */
class WhenClosed(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val installId: String,
    private val question: Int,
    private val gone: () -> Unit,
) {
    private val store = InstallationStore(activity)

    /** A change being checked or made; one at a time. */
    private var job: Job? = null

    /**
     * Run [change] with nothing running in the distro, and nothing starting
     * meanwhile. Asks before it closes something of the user's; TAWC's own
     * helpers, which hold the old binds too, just go.
     */
    fun run(change: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch {
            exclusively { inst ->
                val running = withContext(Dispatchers.IO) { DistroClose.running(activity.applicationContext, inst) }
                if (running.isEmpty()) {
                    if (withContext(Dispatchers.IO) { DistroClose.isClosed(activity.applicationContext, inst) } || close(inst)) change()
                } else {
                    askToClose(inst, running, change)
                }
            }
        }
    }

    private fun askToClose(inst: Installation, running: List<String>, change: suspend () -> Unit) {
        activity.ask(
            activity.getString(R.string.close_distro_title, DistroRegistry.displayLabel(inst)), activity.getString(question, running.joinToString("\n")),
            activity.getString(R.string.close_distro_go), danger = true,
        ) { job = scope.launch { exclusively { if (close(it)) change() } } }
    }

    /** [block] while the distro can't start anything. A close goes on to its end when the screen goes. */
    private suspend fun exclusively(block: suspend (Installation) -> Unit) {
        val inst = withContext(Dispatchers.IO) { store.load(installId) }
        // An installer's processes aren't ours to end.
        if (inst == null || !changeable(inst)) return gone()
        if (!DistroBusy.mark(installId, DistroBusy.BINDS)) {
            toast(activity.getString(R.string.close_distro_busy, DistroRegistry.displayLabel(inst)))
            return
        }
        try {
            block(inst)
        } finally {
            DistroBusy.clear(installId)
        }
    }

    /** False, and says so, if something stayed. */
    private suspend fun close(inst: Installation): Boolean {
        val name = DistroRegistry.displayLabel(inst)
        val progress = scope.launch {
            delay(PROGRESS_AFTER_MS)
            val dialog = MaterialAlertDialogBuilder(activity)
                .setMessage(activity.getString(R.string.close_distro_closing, name))
                .setCancelable(false)
                .show()
            try {
                awaitCancellation()
            } finally {
                dialog.dismiss()
            }
        }
        try {
            val closed = withContext(Dispatchers.IO) { DistroClose.close(activity.applicationContext, inst) }
            if (!closed) toast(activity.getString(R.string.close_distro_failed, name))
            return closed
        } finally {
            progress.cancel()
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val PROGRESS_AFTER_MS = 300L

        fun changeable(inst: Installation) = inst.state == Installation.State.READY || inst.state == Installation.State.FAILED
    }
}
