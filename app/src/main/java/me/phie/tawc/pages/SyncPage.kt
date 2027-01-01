package me.phie.tawc.pages

import android.app.Activity
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.sync.AppSync
import me.phie.tawc.sync.Applied
import me.phie.tawc.sync.GuestFolder
import me.phie.tawc.sync.GuestFolderActivity
import me.phie.tawc.sync.Inventory
import me.phie.tawc.sync.PassphraseDialog
import me.phie.tawc.sync.SyncAskActivity
import me.phie.tawc.sync.SyncConfig
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.sync.SyncHold
import me.phie.tawc.sync.SyncNames
import me.phie.tawc.sync.SyncStatus
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import java.util.Date

/** Keeping a distro the same on several devices: on or off, its folder and name there, and how it stands (notes/sync.md). */
class SyncPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private val store = InstallationStore(host.activity)
    private lateinit var inst: Installation
    private lateinit var config: SyncConfig
    private var catalog: List<CatalogApp> = emptyList()
    private var knownFolder: GuestFolder? = null
    private lateinit var scroll: PageColumn
    private val state by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }

    private lateinit var switch: Row
    private lateinit var folder: Row
    private lateinit var share: Row
    private lateinit var askFirst: Row

    /** The switch was turned on before there was a folder. */
    private var turnOnAfterPick = false
    private val pickFolder = asks("folder", ActivityResultContracts.StartActivityForResult()) { result ->
        val turnOn = turnOnAfterPick
        turnOnAfterPick = false
        val picked = GuestFolderActivity.picked(result.data)
        if (result.resultCode != Activity.RESULT_OK || picked == null) return@asks show()
        val next = config.copy(folder = picked)
        if (config.on || turnOn) begin(next.copy(on = true)) else save(next)
    }

    override fun create(): View {
        scroll = column()
        inst = store.load(distro) ?: return scroll.also { it.post { host.drop(route) } }
        val name = DistroRegistry.displayLabel(inst)
        config = SyncEngine.config(distro) ?: SyncConfig.new(name)
        scroll.add(topBar(str(R.string.distro_sync), name))
        switch = context.switchRow(str(R.string.sync_switch, name), on = config.on) { on -> if (on) turnOn() else save(config.copy(on = false)) }
        folder = context.row(str(R.string.sync_folder_title), icon = R.drawable.sym_folder) { chooseFolder() }
        share = context.row(str(R.string.sync_share_title), icon = R.drawable.sym_edit) { chooseShare() }
        askFirst = context.switchRow(str(R.string.sync_ask_first), str(R.string.sync_ask_first_detail), R.drawable.sym_download, config.askInstalls) { save(config.copy(askInstalls = it)) }
        scroll.add(context.group(switch), 10)
        scroll.add(context.subtitle(str(R.string.sync_intro)), 10)
        scroll.add(context.group(folder, share, askFirst), 6)
        scroll.add(state)
        scroll.add(context.note(str(R.string.sync_per_device)).apply { setPadding(dp(6), dp(16), dp(6), 0) })
        show()
        follow(SyncEngine.status) { renderState() }
        scope.launch {
            val (apps, known) = withContext(Dispatchers.IO) { SyncEngine.catalog to SyncEngine.knownFolder() }
            catalog = apps
            knownFolder = known
            // Usually one folder serves all distros of a device.
            if (config.folder == null && known != null) config = config.copy(folder = known)
            show()
        }
        return scroll
    }

    private fun show() {
        switch.checked = config.on
        folder.detail = config.folder?.let { f ->
            str(R.string.sync_folder_in, f.path, store.load(f.distro)?.let { DistroRegistry.displayLabel(it) } ?: f.distro)
        } ?: str(R.string.sync_folder_detail)
        share.detail = config.share
        askFirst.checked = config.askInstalls
        renderState()
    }

    // ---- choices ------------------------------------------------------------

    private fun save(next: SyncConfig) {
        config = next
        SyncEngine.save(distro, next)
        show()
    }

    private fun turnOn() {
        if (config.folder == null) {
            turnOnAfterPick = true
            return chooseFolder()
        }
        begin(config.copy(on = true))
    }

    private fun chooseFolder() = pickFolder.launch(GuestFolderActivity.intent(activity, config.folder ?: knownFolder ?: GuestFolder(distro, "/root")))

    private fun chooseShare() {
        scope.launch {
            val there = config.folder?.let { withContext(Dispatchers.IO) { SyncEngine.sharesIn(it) } }.orEmpty()
            val sheet = Sheet(context, str(R.string.sync_share_title), str(R.string.sync_share_detail))
            val field = context.input(config.share)
            fun take(typed: String) {
                sheet.close()
                val clean = SyncConfig.cleanShare(typed)
                if (clean == null || clean == config.share) return
                val next = config.copy(share = clean)
                if (config.on) begin(next) else save(next)
            }
            sheet.add(field, 6).add(context.button(str(R.string.action_save), ButtonKind.MAIN) { take(field.text.toString()) }, 12)
            if (there.isNotEmpty()) {
                sheet.add(context.label(str(R.string.sync_share_existing)))
                sheet.add(context.group(*there.map { s -> context.row(s) { take(s) } }.toTypedArray()))
            }
            sheet.show()
        }
    }

    /** Asks once before the first sync with a folder, and for the passphrase if there is none yet. */
    private fun begin(next: SyncConfig) {
        scope.launch {
            suspend fun has() = withContext(Dispatchers.IO) { SyncEngine.hasPassphrase() }
            if (!has()) return@launch PassphraseDialog.show(activity, next = next) { scope.launch { if (has()) begin(next) else show() } }
            val p = withContext(Dispatchers.IO) { runCatching { SyncEngine.preview(distro, next) }.getOrNull() }
            if (p == null || p.paused != null) {
                Toast.makeText(context, p?.paused?.text ?: R.string.sync_preview_failed, Toast.LENGTH_LONG).show()
                return@launch show()
            }
            // Until it is answered, the switch shows what counts.
            show()
            if (p.otherPassphrase) {
                context.ask(str(R.string.sync_passphrase_other_title), str(R.string.sync_passphrase_no), str(R.string.sync_passphrase_set)) {
                    PassphraseDialog.show(activity, next = next) { begin(next) }
                }
                return@launch
            }
            fun line(title: Int, names: List<String>) = names.takeIf { it.isNotEmpty() }?.let { str(title, it.joinToString()) }
            val here = listOfNotNull(
                line(R.string.sync_preview_tiles, p.tiles), line(R.string.sync_preview_changed, p.changed),
                line(R.string.sync_preview_apps, p.apps), line(R.string.sync_preview_networks, p.networks),
                str(R.string.sync_preview_settings).takeIf { p.settings },
            )
            val message = listOfNotNull(
                str(R.string.sync_preview_devices, p.devices.joinToString()).takeIf { p.devices.isNotEmpty() },
                if (here.isEmpty()) str(R.string.sync_preview_nothing) else here.joinToString("\n\n"),
                line(R.string.sync_preview_sent, p.sent),
                str(R.string.sync_preview_partly).takeIf { p.partly },
                str(R.string.sync_preview_keeps),
            ).joinToString("\n\n")
            context.ask(str(R.string.sync_preview_title, DistroRegistry.displayLabel(inst), next.share), message, str(R.string.sync_preview_start)) { save(next) }
        }
    }

    // ---- how it stands ------------------------------------------------------

    private fun add(v: View, top: Int = 0) = state.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(top) })

    private fun renderState() {
        state.removeAllViews()
        if (!config.on) return
        val st = SyncEngine.status.value[distro]
        add(context.label(str(R.string.sync_state_title)))
        val lines = ArrayList<String>()
        val paused = st?.paused
        when {
            st == null -> lines += str(R.string.sync_state_starting)
            paused != null -> lines += str(R.string.sync_state_paused, str(paused.text))
            else -> {
                if (st.jobs.isEmpty() && !st.networksWait && !st.foldersWait) lines += str(R.string.sync_state_done, DateFormat.format("HH:mm", Date(st.lookedAt)))
                lines += if (st.devices.isEmpty()) str(R.string.sync_state_alone) else str(R.string.sync_state_devices, st.devices.joinToString())
                if (st.tooNew) lines += str(R.string.sync_state_too_new)
                if (st.networksWait) lines += str(R.string.sync_state_networks)
                if (st.foldersWait) lines += str(R.string.sync_state_folders)
            }
        }
        val card = context.card()
        lines.forEachIndexed { i, text ->
            card.addView(TextView(context).apply {
                this.text = text
                look(if (i == 0) 16f else 14f, if (i == 0) look.ink else look.muted, if (i == 0) 550 else 400)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { if (i > 0) it.topMargin = context.dp(6) })
        }
        fun button(title: Int, run: () -> Unit) = card.addView(
            context.button(str(title), ButtonKind.MAIN, small = true) { run() },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = context.dp(12) },
        )
        if (paused == SyncStatus.Paused.NO_PASSPHRASE) button(R.string.sync_passphrase_set) { PassphraseDialog.show(activity) }
        st?.question?.takeIf { paused == null }?.let { q ->
            card.addView(context.note(SyncAskActivity.text(context, q)).apply { setPadding(0, dp(10), 0, 0) })
            button(R.string.sync_answer) { activity.startActivity(SyncAskActivity.intent(activity, distro)) }
        }
        add(card)
        if (st == null || paused != null) return
        if (st.jobs.isNotEmpty()) add(context.group(*st.jobs.map { job(it, st.holds[it.key]) }.toTypedArray()), 8)

        add(context.label(str(R.string.sync_passphrase_card)))
        val what = when (st.passphrase) {
            SyncStatus.Shared.YES -> R.string.sync_passphrase_yes
            SyncStatus.Shared.NO -> R.string.sync_passphrase_no
            SyncStatus.Shared.NOT_YET -> R.string.sync_passphrase_not_yet
        }
        val row = context.row(str(if (st.passphrase == SyncStatus.Shared.NO) R.string.sync_passphrase_set else R.string.sync_passphrase_change), str(what), R.drawable.sym_key) { PassphraseDialog.show(activity) }
        if (st.passphrase != SyncStatus.Shared.YES) row.detailColor = context.look.warn
        add(context.group(row))
    }

    private fun job(j: AppSync.Job, hold: SyncHold?): Row {
        val name = SyncNames.of(context, j, catalog)
        val why = str(
            when (j.before?.outcome?.takeIf { hold == null }) {
                Applied.Outcome.UNAVAILABLE -> R.string.sync_job_unavailable
                Applied.Outcome.FAILED -> R.string.sync_job_failed
                Applied.Outcome.SKIPPED -> if (j.install) R.string.sync_job_skipped else R.string.sync_job_kept
                Applied.Outcome.TAKES_OTHERS -> R.string.sync_hold_ask
                null -> (hold ?: SyncHold.BUSY).text
            },
        )
        val waits = hold != null && j.before?.outcome == null
        return context.row(
            name, str(if (j.install) R.string.sync_row_install else R.string.sync_row_remove, why), if (j.install) R.drawable.sym_download else R.drawable.sym_delete,
            onClick = if (waits) null else ({ actions(j, name) }),
        )
    }

    private fun actions(j: AppSync.Job, name: String) {
        val sheet = Sheet(context, name)
        fun action(title: Int, icon: Int, run: () -> Unit) = context.row(str(title), icon = icon) {
            sheet.close()
            run()
        }
        sheet.add(
            context.group(
                action(R.string.sync_job_retry, R.drawable.sym_restart_alt) { SyncEngine.retry(distro, j) },
                if (j.install && !j.isRepo) action(R.string.sync_job_terminal, R.drawable.sym_terminal) { inTerminal(j, name) } else null,
                if (j.before?.outcome != Applied.Outcome.SKIPPED) {
                    action(if (j.install) R.string.sync_job_skip else R.string.sync_job_keep, R.drawable.sym_close) { SyncEngine.skip(distro, j) }
                } else {
                    null
                },
            ),
            10,
        )
        sheet.show()
    }

    /** The same install where the user sees and answers it. */
    private fun inTerminal(j: AppSync.Job, name: String) {
        val family = DistroRegistry.forInstallation(inst)?.appFamily ?: return
        if (!Inventory.PACKAGE_NAME.matches(j.name)) return
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { AppCatalog.syncGuestFiles(context.applicationContext) } }
            val id = if (j.isApp) j.name else "pkg:${j.name}"
            Runs.start(activity, distro, Run.Kind.INSTALL, str(R.string.run_installing, name), "bash ${AppCatalog.GUEST_DIR}/run.sh $family $id")
                ?.let { open(Route(Route.Kind.LOG, it.id.toString())) }
        }
    }
}
