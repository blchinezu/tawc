package me.phie.tawc.folders

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import me.phie.tawc.R
import me.phie.tawc.Screens
import me.phie.tawc.SplitScreen
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockPasswordDialog
import me.phie.tawc.ui.DialogHostActivity
import me.phie.tawc.ui.ask
import java.util.concurrent.CompletableFuture

/** Asks the user something about a remote folder, over whatever of TAWC is in front. */
internal object FolderAsk {
    /** Ends a question that nobody needs answered any more. */
    class Ticket {
        @Volatile var isOver = false
            private set
        private var close: (() -> Unit)? = null

        /** Runs [f] then, or now. */
        fun whenOver(f: () -> Unit) {
            if (synchronized(this) { if (!isOver) close = f; isOver }) f()
        }

        fun end() = synchronized(this) {
            isOver = true
            close.also { close = null }
        }?.invoke() ?: Unit
    }

    /** [show] gets the screen and what ends it; [gone] runs when the screen is gone, answered or not. */
    private class Job(val show: (Activity, finish: () -> Unit) -> Unit, val gone: () -> Unit)

    private val pending = HashMap<Int, Job>()
    private var nextToken = 1
    private val main = Handler(Looper.getMainLooper())

    private fun open(context: Context, job: Job) {
        val token = nextToken++
        pending[token] = job
        val intent = FolderAskActivity.intent(context, token)
        // Part of that window: behind another one it would be lost.
        val front = SplitScreen.front()
        try {
            if (front != null) front.startActivity(intent) else Screens.start(context, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            pending.remove(token)
            job.gone()
        }
    }

    /** The fingerprint or what else opens locks here. [done] runs once. Main thread. */
    fun unlock(context: Context, title: String, done: (Boolean) -> Unit) {
        var over = false
        fun answer(ok: Boolean) {
            if (over) return
            over = true
            done(ok)
        }
        open(context, Job({ activity, finish ->
            DistroLock.authenticate(activity, title) { ok ->
                answer(ok)
                finish()
            }
        }, { answer(false) }))
    }

    /** Blocks until [question] about the folder [name] is answered; null if it isn't. One at a time. */
    fun ask(context: Context, name: String, question: FolderQuestion, ticket: Ticket): String? {
        val answer = CompletableFuture<String?>()
        var close: (() -> Unit)? = null
        ticket.whenOver {
            answer.complete(null)
            main.post { close?.invoke() }
        }
        main.post {
            if (!answer.isDone) open(context, Job({ activity, finish ->
                close = finish
                if (answer.isDone) return@Job finish()
                fun done(text: String?) {
                    answer.complete(text)
                    finish()
                }
                when (question) {
                    is FolderQuestion.Key -> activity.ask(
                        activity.getString(R.string.folders_key_title), activity.getString(R.string.folders_key, question.text.trust()),
                        activity.getString(R.string.folders_key_yes),
                    ) { answer.complete("yes") }.setOnDismissListener { done(null) }
                    is FolderQuestion.Elsewhere -> activity.ask(
                        activity.getString(R.string.folders_move_title, name),
                        activity.resources.getQuantityString(R.plurals.folders_move, question.files, question.files, question.before, question.now),
                        activity.getString(R.string.folders_move_yes),
                    ) { answer.complete("yes") }.setOnDismissListener { done(null) }
                    is FolderQuestion.Secret -> {
                        val form = LockPasswordDialog.Form(activity)
                        form.text(question.text)
                        val field = form.field(R.string.ssh_password)
                        form.show(name, android.R.string.ok, field, ::done) { finish -> finish(field.value) }
                        if (question.wrong) field.fail(activity.getString(R.string.folders_wrong))
                    }
                }
            }, { answer.complete(null) }))
        }
        return answer.get()
    }

    /** ssh's question without the part that says what to type. */
    private fun String.trust() = lines().filter { "(yes/no" !in it }.joinToString("\n").trim()

    /** The job waiting on [token], once. */
    internal fun take(token: Int): Pair<(Activity, () -> Unit) -> Unit, () -> Unit>? = pending.remove(token)?.let { it.show to it.gone }
}

/** [FolderAsk]'s screen: only its dialog is seen. */
class FolderAskActivity : DialogHostActivity() {
    private var gone: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated after the process died: who asked went with it.
        val (show, gone) = FolderAsk.take(intent.getIntExtra(EXTRA_TOKEN, 0)) ?: return finish()
        this.gone = gone
        show(this, ::finish)
    }

    override fun onDestroy() {
        super.onDestroy()
        gone?.invoke()
    }

    companion object {
        private const val EXTRA_TOKEN = "token"

        internal fun intent(context: Context, token: Int): Intent =
            Intent(context, FolderAskActivity::class.java).putExtra(EXTRA_TOKEN, token)
    }
}
