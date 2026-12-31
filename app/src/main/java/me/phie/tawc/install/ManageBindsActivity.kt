package me.phie.tawc.install

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.session.DistroClose
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.ui.verticalLp
import org.json.JSONArray

/**
 * Add/edit/remove screen for an install's [ExternalBind] list
 * (notes/external-binds.md). Two callers, two modes:
 *
 *   - [EXTRA_INSTALL_ID] (from a distro's page): edits the
 *     persisted metadata directly — every mutation saves through
 *     [InstallationStore].
 *   - [EXTRA_BINDS] (from [me.phie.tawc.pages.SetupPage], pre-install): edits an
 *     in-memory list and publishes every mutation via
 *     `setResult(RESULT_OK, [EXTRA_BINDS] = json)` so backing out at
 *     any point hands the caller the latest list.
 *
 * A program goes on with the binds it was started with, so an installed
 * distro's can only be changed while nothing runs in it ([whenClosed]).
 *
 * Guest paths are typed; host paths come from [DirectoryPickerActivity]
 * (or are typed — the picker can't reach what it can't read, e.g. a
 * path that needs the not-yet-granted all-files access).
 */
class ManageBindsActivity : TawcActivity() {

    private val store by lazy { InstallationStore(this) }
    private var installId: String? = null
    private val binds = mutableListOf<ExternalBind>()

    /** Binds with files of the distro below them. */
    private var hidden = emptyMap<ExternalBind, BindShadow.Hidden>()
    private var hiddenJob: Job? = null

    /** A change being checked or made; one at a time. */
    private var changeJob: Job? = null

    private lateinit var scaffold: me.phie.tawc.ui.Scaffold
    private lateinit var listColumn: LinearLayout
    private lateinit var grantBanner: View

    /** Host-path field of the currently open add/edit dialog, where the
     * directory picker's result lands. Null when no dialog is open. */
    private var pickerTargetField: EditText? = null
    private val pickHostDir = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val path = result.data?.getStringExtra(DirectoryPickerActivity.EXTRA_PATH)
        if (result.resultCode == Activity.RESULT_OK && path != null) {
            pickerTargetField?.setText(path)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installId = intent?.getStringExtra(EXTRA_INSTALL_ID)

        binds.clear()
        binds.addAll(loadInitialBinds(savedInstanceState?.getString(KEY_BINDS)))
        // Recreation (e.g. rotation) clears any result set by the old
        // instance; re-arm it or edits made before the config change
        // would vanish if the user backs out without further edits.
        if (installId == null) publishResult()

        scaffold = buildChildScreen(getString(R.string.title_manage_binds))
        installId?.let { id -> scaffold.toolbar.sub = store.load(id)?.let { DistroRegistry.displayLabel(it) } }
        grantBanner = group(
            row(getString(R.string.manage_binds_grant_button), getString(R.string.manage_binds_grant_banner), R.drawable.sym_folder_shared) {
                AllFilesAccess.openSettings(this)
            }.apply { detailColor = look.bad },
        )
        listColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scaffold.content.addView(
            ScrollView(this).apply {
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(24))
                addView(listColumn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
        )
        scaffold.content.addView(
            button(getString(R.string.manage_binds_add), ButtonKind.MAIN, R.drawable.sym_add) { whenClosed { showEditDialog(null) } },
            verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(12) },
        )

        setContentView(scaffold.root)
        renderList()
    }

    override fun onResume() {
        super.onResume()
        // Grant state may have flipped during a settings round-trip.
        updateGrantBanner()
        findHidden()
    }

    /**
     * Run [change] with nothing running in the distro, and nothing starting
     * meanwhile. Asks before it closes something of the user's; TAWC's own
     * helpers, which hold the old binds too, just go.
     */
    private fun whenClosed(change: () -> Unit) {
        val id = installId ?: return change()
        if (changeJob?.isActive == true) return
        changeJob = lifecycleScope.launch {
            exclusively(id) { inst ->
                val running = withContext(Dispatchers.IO) { DistroClose.running(applicationContext, inst) }
                if (running.isEmpty()) {
                    if (withContext(Dispatchers.IO) { DistroClose.isClosed(applicationContext, inst) } || close(inst)) change()
                } else {
                    askToClose(inst, running, change)
                }
            }
        }
    }

    private fun askToClose(inst: Installation, running: List<String>, change: () -> Unit) {
        ask(
            getString(R.string.close_distro_title, DistroRegistry.displayLabel(inst)), getString(R.string.close_distro_binds, running.joinToString("\n")),
            getString(R.string.close_distro_go), danger = true,
        ) { changeJob = lifecycleScope.launch { exclusively(inst.id) { if (close(it)) change() } } }
    }

    /** [block] while the distro can't start anything. A close goes on to its end when this screen goes. */
    private suspend fun exclusively(id: String, block: suspend (Installation) -> Unit) {
        val inst = withContext(Dispatchers.IO) { store.load(id) }
        // As in [commit]: an installer's processes aren't ours to end.
        if (inst == null || !changeable(inst)) return finish()
        if (!DistroBusy.mark(id, DistroBusy.BINDS)) {
            toast(getString(R.string.close_distro_busy, DistroRegistry.displayLabel(inst)))
            return
        }
        try {
            block(inst)
        } finally {
            DistroBusy.clear(id)
        }
    }

    /** False, and says so, if something stayed. */
    private suspend fun close(inst: Installation): Boolean {
        val name = DistroRegistry.displayLabel(inst)
        val progress = lifecycleScope.launch {
            delay(PROGRESS_AFTER_MS)
            val dialog = MaterialAlertDialogBuilder(this@ManageBindsActivity)
                .setMessage(getString(R.string.close_distro_closing, name))
                .setCancelable(false)
                .show()
            try {
                awaitCancellation()
            } finally {
                dialog.dismiss()
            }
        }
        try {
            val closed = withContext(Dispatchers.IO) { DistroClose.close(applicationContext, inst) }
            if (!closed) toast(getString(R.string.close_distro_failed, name))
            return closed
        } finally {
            progress.cancel()
        }
    }

    /** Add [new] or remove [old], the other being null. */
    private fun replace(old: ExternalBind?, new: ExternalBind?) = whenClosed {
        warnThen(old, new) {
            // Something may have started while the warning was up.
            whenClosed {
                if (old != null) binds.remove(old)
                if (new != null) binds.add(new)
                commit()
            }
        }
    }

    /**
     * [go] after a warning, if [new] in place of [old] hides files of the
     * distro, or brings back a folder Syncthing would then sync.
     */
    private fun warnThen(old: ExternalBind?, new: ExternalBind?, go: () -> Unit) {
        val id = installId
        if (id == null || old?.guestPath == new?.guestPath) return go()
        lifecycleScope.launch {
            val rootfs = store.rootfsDir(id)
            val (hides, shows) = withContext(Dispatchers.IO) {
                Pair(
                    new?.let { BindShadow.below(rootfs, it.guestPath, binds.toList()) }?.takeIf { it.files > 0 },
                    old?.let { BindShadow.below(rootfs, it.guestPath, binds.toList()) }?.takeIf { it.synced },
                )
            }
            val warnings = ArrayList<String>()
            if (hides != null) {
                warnings += resources.getQuantityString(
                    R.plurals.manage_binds_will_hide, hides.files.toInt(),
                    new?.guestPath.orEmpty(), hides.files.toInt(), Formatter.formatFileSize(this@ManageBindsActivity, hides.bytes),
                )
                if (hides.synced) warnings += getString(R.string.manage_binds_will_hide_synced)
            }
            if (shows != null) warnings += getString(R.string.manage_binds_remove_synced, old?.guestPath.orEmpty())
            if (warnings.isEmpty()) return@launch go()
            ask(
                getString(if (hides != null) R.string.manage_binds_hide_title else R.string.manage_binds_remove_title), warnings.joinToString("\n\n"),
                getString(if (new != null) R.string.manage_binds_hide_go else R.string.action_remove), danger = true,
            ) { go() }
        }
    }

    /** Look below the binds, and show what is there on their cards. */
    private fun findHidden() {
        val id = installId ?: return
        hiddenJob?.cancel()
        hiddenJob = lifecycleScope.launch {
            val now = binds.toList()
            val found = runInterruptible(Dispatchers.IO) { BindShadow.all(store.rootfsDir(id), now) }
            if (found == hidden) return@launch
            hidden = found
            renderList()
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun changeable(inst: Installation) =
        inst.state == Installation.State.READY || inst.state == Installation.State.FAILED

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_BINDS, ExternalBind.toJsonArray(binds).toString())
    }

    private fun loadInitialBinds(savedJson: String?): List<ExternalBind> {
        if (savedJson != null) {
            return runCatching { ExternalBind.fromJsonArray(JSONArray(savedJson)) }
                .getOrDefault(emptyList())
        }
        installId?.let { id -> return store.load(id)?.externalBinds ?: emptyList() }
        val json = intent?.getStringExtra(EXTRA_BINDS) ?: return emptyList()
        return runCatching { ExternalBind.fromJsonArray(JSONArray(json)) }
            .getOrDefault(emptyList())
    }

    /** Persist/publish [binds] after a mutation, then re-render. */
    private fun commit() {
        val id = installId
        if (id != null) {
            // Re-check state at write time, not just when DistroInfo
            // rendered the button: a service job (broker-initiated
            // install/uninstall) may have started while this screen was
            // open, and its metadata writes must not interleave with
            // ours. [InstallationStore.update] re-reads and applies the
            // edit under a per-id lock, so the gate and the write are
            // atomic against other in-process writers.
            val saved = store.update(id) { current ->
                if (changeable(current)) current.copy(externalBinds = binds.toList()) else null
            }
            if (saved == null) {
                // Uninstalled or mid-mutation underneath us — bail
                // rather than fight the service over the file.
                finish()
                return
            }
        } else {
            publishResult()
        }
        renderList()
        updateGrantBanner()
        findHidden()
    }

    /** Result mode: hand the caller the current list. */
    private fun publishResult() {
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(EXTRA_BINDS, ExternalBind.toJsonArray(binds).toString()),
        )
    }

    private fun updateGrantBanner() {
        val show = !AllFilesAccess.granted()
        grantBanner.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun renderList() {
        listColumn.removeAllViews()
        listColumn.addView(subtitle(getString(R.string.manage_binds_intro)))
        listColumn.addView(grantBanner, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(10)))
        if (binds.isEmpty()) {
            listColumn.addView(note(getString(R.string.manage_binds_empty)).apply { setPadding(dp(6), dp(6), dp(6), dp(6)) })
        } else {
            listColumn.addView(group(*binds.mapIndexed { i, b -> bindRow(b, i) }.toTypedArray()))
        }
        // Folders that surely don't exist are left out. Without the permission
        // nothing is known about them, so all are offered.
        val suggestions = AllFilesAccess.commonDirBinds().filter { common ->
            binds.none { it.guestPath == common.guestPath } &&
                !AllFilesAccess.hostDirVerifiablyMissing(common.hostPath)
        }
        if (suggestions.isEmpty()) return
        listColumn.addView(label(getString(R.string.manage_binds_suggested)))
        listColumn.addView(group(*suggestions.map { b ->
            row(b.guestPath, b.hostPath + if (b.readOnly) ", " + getString(R.string.manage_binds_read_only) else "", R.drawable.sym_add) {
                val problem = validate(b, null)
                if (problem != null) toast(problem) else replace(null, b)
            }
        }.toTypedArray()))
    }

    /** Where it is in the distro, over the Android folder it shows. */
    private fun bindRow(bind: ExternalBind, index: Int): View =
        row(bind.guestPath, bind.hostPath + if (bind.readOnly) ", " + getString(R.string.manage_binds_read_only) else "", R.drawable.sym_folder_shared) {
            whenClosed { showEditDialog(index) }
        }.apply {
            hidden[bind]?.let {
                below(note(resources.getQuantityString(R.plurals.manage_binds_hidden, it.files.toInt(), it.files.toInt(), Formatter.formatFileSize(context, it.bytes)), look.warn, 13.5f), 3)
            }
            trailing(iconButton(R.drawable.sym_delete, getString(R.string.manage_binds_remove, bind.guestPath), look.muted) { replace(bind, null) }, 48)
        }

    /** Add (`editIndex == null`) or edit (`editIndex` set) one bind. */
    private fun showEditDialog(editIndex: Int?) {
        val existing = editIndex?.let { binds[it] }

        // "URI" keeps keyboards from correcting it, without what a password brings along.
        fun pathField(value: String?, hint: String): EditText = input(value.orEmpty(), hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            typeface = Typeface.MONOSPACE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }

        val guestField = pathField(existing?.guestPath, "~/Downloads")
        val hostField = pathField(existing?.hostPath, "/sdcard/Download")
        var readOnly = existing?.readOnly ?: false
        val sheet = Sheet(this, getString(if (existing == null) R.string.manage_binds_add_title else R.string.manage_binds_edit_title))
        sheet.add(label(getString(R.string.manage_binds_host_label))).add(hostField)
        sheet.add(
            group(
                row(getString(R.string.manage_binds_browse), icon = R.drawable.sym_folder) {
                    pickerTargetField = hostField
                    pickHostDir.launch(DirectoryPickerActivity.intentFor(this, hostField.text.toString().trim().ifEmpty { null }))
                },
            ),
            8,
        )
        sheet.add(label(getString(R.string.manage_binds_guest_label))).add(guestField)
        sheet.add(group(switchRow(getString(R.string.manage_binds_read_only), getString(R.string.manage_binds_read_only_detail), on = readOnly) { readOnly = it }), 14)
        // It stays open while something is wrong.
        sheet.add(button(getString(R.string.action_save), ButtonKind.MAIN) {
            val candidate = ExternalBind(
                hostPath = hostField.text.toString().trim().let {
                    if (it.length > 1) it.trimEnd('/') else it
                },
                guestPath = expandGuestHome(guestField.text.toString().trim()).let {
                    if (it.length > 1) it.trimEnd('/') else it
                },
                readOnly = readOnly,
            )
            val problem = validate(candidate, editIndex)
            if (problem != null) {
                toast(problem)
                return@button
            }
            warnThen(existing, candidate) {
                // Something may have started while the dialog was open.
                whenClosed {
                    if (editIndex == null) binds.add(candidate) else binds[editIndex] = candidate
                    commit()
                    sheet.close()
                }
            }
        }, 18)
        sheet.show()
    }

    /** Expand a leading `~` in a typed guest path to the guest home.
     * Saved binds stay absolute so downstream consumers (persistence,
     * tawcroot `-b` specs) never see a tilde. Other forms (`~user`)
     * pass through and fail the must-be-absolute check. Host paths get
     * no expansion — Android has no meaningful `~`. */
    private fun expandGuestHome(path: String): String = when {
        path == "~" -> RootfsEnv.GUEST_HOME
        path.startsWith("~/") -> RootfsEnv.GUEST_HOME + path.substring(1)
        else -> path
    }

    private fun validate(candidate: ExternalBind, editIndex: Int?): String? {
        candidate.validationError()?.let { return it }
        if (editIndex == null && binds.size >= ExternalBind.MAX_BINDS) {
            return getString(R.string.manage_binds_too_many, ExternalBind.MAX_BINDS)
        }
        if (binds.withIndex().any { (i, b) -> i != editIndex && b.guestPath == candidate.guestPath }) {
            return getString(R.string.manage_binds_duplicate_guest, candidate.guestPath)
        }
        // Sources are never auto-created, so a typo here would
        // otherwise surface only at launch time.
        if (AllFilesAccess.hostDirVerifiablyMissing(candidate.hostPath)) {
            return getString(R.string.manage_binds_host_missing, candidate.hostPath)
        }
        return null
    }

    companion object {
        /** Edit the persisted bind list of an existing install. */
        const val EXTRA_INSTALL_ID = "installId"

        /** Edit a JSON bind list in memory; result carries the same key. */
        const val EXTRA_BINDS = "binds"

        private const val PROGRESS_AFTER_MS = 300L
        private const val KEY_BINDS = "tawc.managebinds.binds"

        fun intentForInstall(context: Context, installId: String): Intent =
            Intent(context, ManageBindsActivity::class.java)
                .putExtra(EXTRA_INSTALL_ID, installId)

        fun intentForResult(context: Context, bindsJson: String): Intent =
            Intent(context, ManageBindsActivity::class.java)
                .putExtra(EXTRA_BINDS, bindsJson)
    }
}
