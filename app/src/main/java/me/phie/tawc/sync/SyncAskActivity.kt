package me.phie.tawc.sync

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.zerotier.ZtGate

/** Sync's questions ([SyncQuestion]), over the distro's home or from their notification. */
class SyncAskActivity : TawcActivity() {
    private var installId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installId = intent.getStringExtra(EXTRA_ID).orEmpty()
        up = this
        // A look while this was starting may have put one up.
        SyncAlerts.clearQuestion(this, installId)
        val q = SyncEngine.status.value[installId]?.question ?: return finish()
        when (q) {
            is SyncQuestion.Go -> go(q)
            is SyncQuestion.Mobile -> dialog(q)
                .setNegativeButton(R.string.sync_mobile_wait) { _, _ -> later(q) }
                .setPositiveButton(R.string.sync_mobile_now) { _, _ -> done { SyncEngine.overMobile(installId, q) } }
                .stay()
            is SyncQuestion.Network -> dialog(q)
                .setNeutralButton(R.string.sync_later) { _, _ -> later(q) }
                .setNegativeButton(R.string.sync_network_without) { _, _ -> done { SyncEngine.direct(installId, q) } }
                .setPositiveButton(R.string.sync_network_connect) { _, _ ->
                    SyncEngine.later(installId, q)
                    done { ZtGate.runWhenConnected(applicationContext, installId) { SyncEngine.kick(0) } }
                }
                .stay()
            is SyncQuestion.Along -> dialog(q)
                .setNegativeButton(if (q.job.install) R.string.sync_along_not else R.string.sync_along_keep) { _, _ ->
                    done { SyncEngine.along(installId, q, false) }
                }
                .setPositiveButton(if (q.job.install) R.string.action_install else R.string.action_remove) { _, _ ->
                    done { SyncEngine.along(installId, q, true) }
                }
                .stay()
        }
    }

    /** It may come up under a finger that was after something else: only Back and its buttons close it. */
    private fun MaterialAlertDialogBuilder.stay() = show().setCanceledOnTouchOutside(false)

    private fun dialog(q: SyncQuestion) = MaterialAlertDialogBuilder(this)
        .setTitle(title())
        .setMessage(text(this, q))
        .setOnCancelListener { later(q) }

    private fun title() = getString(
        R.string.sync_ask_title, InstallationStore(this).load(installId)?.let { DistroRegistry.displayLabel(it) } ?: installId,
    )

    private fun go(q: SyncQuestion.Go) {
        val apps = SyncEngine.catalog
        val names = q.jobs.map { j ->
            val name = SyncNames.of(this, j, apps)
            if (j.install) name else getString(R.string.sync_go_remove, name)
        }
        val ticked = BooleanArray(q.jobs.size) { true }
        // A list and a message don't go together: the title says what it is about.
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.sync_go_title, title()))
            .setMultiChoiceItems(names.toTypedArray(), ticked) { _, i, on -> ticked[i] = on }
            .setNegativeButton(R.string.sync_later) { _, _ -> later(q) }
            .setPositiveButton(R.string.sync_go) { _, _ ->
                done { SyncEngine.go(installId, q, q.jobs.filterIndexed { i, _ -> ticked[i] }.map { it.key }.toSet()) }
            }
            .setOnCancelListener { later(q) }
            .stay()
    }

    private fun later(q: SyncQuestion) = done { SyncEngine.later(installId, q) }

    private fun done(action: () -> Unit) {
        action()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    /** Before the home behind it is back, which may have the next question. */
    override fun onPause() {
        if (isFinishing) gone()
        super.onPause()
    }

    override fun onDestroy() {
        gone()
        super.onDestroy()
    }

    private fun gone() {
        if (up === this) up = null
    }

    companion object {
        private const val EXTRA_ID = "id"

        /** The one on screen. */
        @Volatile
        private var up: SyncAskActivity? = null
        private var startedAt = 0L

        /** Whether [installId]'s question is on screen. */
        fun isUp(installId: String) = up?.installId == installId

        fun intent(context: Context, installId: String): Intent =
            Intent(context, SyncAskActivity::class.java).putExtra(EXTRA_ID, installId)

        /** Over [activity], unless one is up. Main thread. */
        fun show(activity: Context, installId: String) {
            val now = SystemClock.elapsedRealtime()
            if (up != null || now - startedAt < 2000) return
            startedAt = now
            activity.startActivity(intent(activity, installId))
        }

        fun text(context: Context, q: SyncQuestion): String {
            fun names(jobs: List<AppSync.Job>) = jobs.joinToString { SyncNames.of(context, it, SyncEngine.catalog) }
            return when (q) {
                is SyncQuestion.Go -> {
                    val (add, gone) = q.jobs.partition { it.install }
                    listOfNotNull(
                        add.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.sync_go_install, names(it)) },
                        gone.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.sync_go_removals, names(it)) },
                    ).joinToString("\n")
                }
                is SyncQuestion.Mobile -> {
                    val size = q.bytes?.let { context.getString(R.string.sync_mobile_size, Formatter.formatShortFileSize(context, it)) }
                        ?: context.getString(R.string.sync_mobile_size_unknown)
                    context.getString(if (q.roaming) R.string.sync_mobile_roaming else R.string.sync_mobile_text, names(q.jobs), size)
                }
                is SyncQuestion.Network ->
                    context.resources.getQuantityString(R.plurals.sync_network_text, q.jobs.size, q.jobs.size, q.network)
                is SyncQuestion.Along -> context.getString(
                    if (q.job.install) R.string.sync_along_install else R.string.sync_along_remove,
                    SyncNames.of(context, q.job, SyncEngine.catalog), q.others.joinToString(),
                )
            }
        }
    }
}
