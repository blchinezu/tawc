package me.phie.tawc.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.MainActivity
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.TawcActivity
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.choiceGroup
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp
import java.util.Date

/** A distro's sync: on or off, its folder and name there, and how it stands (notes/sync.md). */
class SyncActivity : TawcActivity() {
    private val store by lazy { InstallationStore(this) }
    private lateinit var inst: Installation
    private lateinit var config: SyncConfig
    private var catalog: List<CatalogApp> = emptyList()
    private var knownFolder: GuestFolder? = null
    private lateinit var form: LinearLayout
    private lateinit var state: LinearLayout
    private var watch: Job? = null
    /** The switch was turned on before there was a folder. */
    private var turnOnAfterPick = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val turnOn = turnOnAfterPick
        turnOnAfterPick = false
        val folder = GuestFolderActivity.picked(result.data)
        if (result.resultCode != Activity.RESULT_OK || folder == null) return@registerForActivityResult build()
        val next = config.copy(folder = folder)
        if (config.on || turnOn) begin(next.copy(on = true)) else save(next)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        turnOnAfterPick = savedInstanceState?.getBoolean(KEY_TURN_ON) == true
        val scaffold = buildChildScreen(getString(R.string.sync_title))
        form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        state = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scaffold.content.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(scaffold.root)
        inst = store.load(id) ?: return finish()
        config = SyncEngine.config(id) ?: SyncConfig.new(DistroRegistry.displayLabel(inst))
        build()
        lifecycleScope.launch {
            val (apps, folder) = withContext(Dispatchers.IO) { SyncEngine.catalog to SyncEngine.knownFolder() }
            catalog = apps
            knownFolder = folder
            // Usually one folder serves all distros of a device.
            if (config.folder == null && folder != null) config = config.copy(folder = folder)
            build()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_TURN_ON, turnOnAfterPick)
    }

    override fun onStart() {
        super.onStart()
        watch = lifecycleScope.launch { SyncEngine.status.collect { renderState() } }
    }

    override fun onStop() {
        watch?.cancel()
        super.onStop()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: CharSequence, size: Float = 15f, dim: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        if (dim) alpha = 0.7f
    }

    private fun card(title: Int?, build: LinearLayout.() -> Unit): View = tawcCard().apply {
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            title?.let { addView(text(getString(it), 16f).apply { setTypeface(typeface, android.graphics.Typeface.BOLD) }) }
            build()
        })
    }

    private fun add(v: View) = form.addView(v, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(12)))

    private fun build() {
        form.removeAllViews()
        val label = DistroRegistry.displayLabel(inst)
        add(card(null) {
            addView(MaterialSwitch(context).apply {
                text = getString(R.string.sync_switch, label)
                textSize = 16f
                isChecked = config.on
                setOnClickListener { if (isChecked) turnOn() else save(config.copy(on = false)) }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(text(getString(R.string.sync_intro), 13f, dim = true))
        })
        add(card(R.string.sync_folder_title) {
            addView(text(config.folder?.let(::describe) ?: getString(R.string.sync_folder_none)))
            addView(text(getString(R.string.sync_folder_detail), 13f, dim = true))
            addView(tonalButton(getString(R.string.sync_folder_choose)) { chooseFolder() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        add(card(R.string.sync_share_title) {
            addView(text(config.share))
            addView(text(getString(R.string.sync_share_detail), 13f, dim = true))
            addView(tonalButton(getString(R.string.sync_share_change)) { chooseShare() }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })
        add(card(R.string.sync_installs_title) {
            val group = choiceGroup()
            for ((ask, title) in listOf(false to R.string.sync_installs_auto, true to R.string.sync_installs_ask)) {
                group.addView(RadioButton(context).apply {
                    id = if (ask) 2 else 1
                    text = getString(title)
                    textSize = 15f
                    isChecked = config.askInstalls == ask
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            group.setOnCheckedChangeListener { _, id -> save(config.copy(askInstalls = id == 2)) }
            addView(group)
            addView(CheckBox(context).apply {
                text = getString(R.string.sync_mobile_setting)
                textSize = 15f
                isChecked = Settings.syncOverMobile
                setOnCheckedChangeListener { _, on ->
                    Settings.syncOverMobile = on
                    SyncEngine.kick(0)
                }
            })
            addView(text(getString(R.string.sync_mobile_setting_detail), 13f, dim = true))
        })
        (state.parent as? LinearLayout)?.removeView(state)
        add(state)
        add(text(getString(R.string.sync_per_device), 13f, dim = true))
        renderState()
    }

    /** A folder and whose it is. */
    private fun describe(f: GuestFolder): String {
        val owner = store.load(f.distro)?.let { DistroRegistry.displayLabel(it) } ?: f.distro
        return getString(R.string.sync_folder_in, f.path, owner)
    }

    // --- Choices -------------------------------------------------------------

    private fun save(next: SyncConfig) {
        config = next
        SyncEngine.save(inst.id, next)
        build()
    }

    private fun turnOn() {
        if (config.folder == null) {
            turnOnAfterPick = true
            return chooseFolder()
        }
        begin(config.copy(on = true))
    }

    private fun chooseFolder() =
        pickFolder.launch(GuestFolderActivity.intent(this, config.folder ?: knownFolder ?: GuestFolder(inst.id, "/root")))

    private fun chooseShare() {
        val folder = config.folder
        lifecycleScope.launch {
            val shares = folder?.let { withContext(Dispatchers.IO) { SyncEngine.sharesIn(it) } }.orEmpty()
            val field = EditText(this@SyncActivity).apply {
                isSingleLine = true
                setText(config.share)
            }
            val dialog = MaterialAlertDialogBuilder(this@SyncActivity)
                .setTitle(R.string.sync_share_title)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_save) { _, _ ->
                    val share = SyncConfig.cleanShare(field.text.toString())
                    if (share != null && share != config.share) {
                        val next = config.copy(share = share)
                        if (config.on) begin(next) else save(next)
                    }
                }
            dialog.setView(LinearLayout(this@SyncActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                if (shares.isNotEmpty()) addView(text(getString(R.string.sync_share_existing), 13f, dim = true))
                for (s in shares) addView(tonalButton(s) { field.setText(s) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            })
            dialog.show()
        }
    }

    /** Asks once before the first sync with a folder, and for the passphrase if there is none yet. */
    private fun begin(next: SyncConfig) {
        lifecycleScope.launch {
            suspend fun has() = withContext(Dispatchers.IO) { SyncEngine.hasPassphrase() }
            if (!has()) {
                return@launch PassphraseDialog.show(this@SyncActivity, next = next) {
                    lifecycleScope.launch { if (has()) begin(next) else build() }
                }
            }
            val p = withContext(Dispatchers.IO) { runCatching { SyncEngine.preview(inst.id, next) }.getOrNull() }
            if (p == null || p.paused != null) {
                Toast.makeText(this@SyncActivity, p?.paused?.text ?: R.string.sync_preview_failed, Toast.LENGTH_LONG).show()
                return@launch build()
            }
            if (p.otherPassphrase) {
                MaterialAlertDialogBuilder(this@SyncActivity)
                    .setTitle(R.string.sync_passphrase_other_title)
                    .setMessage(R.string.sync_passphrase_no)
                    .setNegativeButton(R.string.action_cancel) { _, _ -> build() }
                    .setOnCancelListener { build() }
                    .setPositiveButton(R.string.sync_passphrase_set) { _, _ -> PassphraseDialog.show(this@SyncActivity, next = next) { begin(next) } }
                    .show()
                return@launch
            }
            fun line(title: Int, names: List<String>) = names.takeIf { it.isNotEmpty() }?.let { getString(title, it.joinToString()) }
            val here = listOfNotNull(
                line(R.string.sync_preview_tiles, p.tiles), line(R.string.sync_preview_changed, p.changed),
                line(R.string.sync_preview_apps, p.apps), line(R.string.sync_preview_networks, p.networks),
                getString(R.string.sync_preview_settings).takeIf { p.settings },
            )
            val message = listOfNotNull(
                getString(R.string.sync_preview_devices, p.devices.joinToString()).takeIf { p.devices.isNotEmpty() },
                if (here.isEmpty()) getString(R.string.sync_preview_nothing) else here.joinToString("\n\n"),
                line(R.string.sync_preview_sent, p.sent),
                getString(R.string.sync_preview_partly).takeIf { p.partly },
                getString(R.string.sync_preview_keeps),
            ).joinToString("\n\n")
            MaterialAlertDialogBuilder(this@SyncActivity)
                .setTitle(getString(R.string.sync_preview_title, DistroRegistry.displayLabel(inst), next.share))
                .setMessage(message)
                .setNegativeButton(R.string.action_cancel) { _, _ -> build() }
                .setOnCancelListener { build() }
                .setPositiveButton(R.string.sync_preview_start) { _, _ -> save(next) }
                .show()
        }
    }

    // --- How it stands ---------------------------------------------------------

    private fun renderState() {
        state.removeAllViews()
        if (!::config.isInitialized || !config.on) return
        val st = SyncEngine.status.value[inst.id]
        state.addView(card(R.string.sync_state_title) {
            fun line(s: String) = addView(text(s), verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(4)))
            if (st == null) return@card line(getString(R.string.sync_state_starting))
            st.paused?.let {
                line(getString(R.string.sync_state_paused, getString(it.text)))
                if (it == SyncStatus.Paused.NO_PASSPHRASE) addView(passphraseButton(R.string.sync_passphrase_set), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                return@card
            }
            line(
                if (st.devices.isEmpty()) getString(R.string.sync_state_alone)
                else getString(R.string.sync_state_devices, st.devices.joinToString()),
            )
            if (st.tooNew) line(getString(R.string.sync_state_too_new))
            if (st.networksWait) line(getString(R.string.sync_state_networks))
            if (st.jobs.isEmpty() && !st.networksWait) {
                line(getString(R.string.sync_state_done, DateFormat.format("HH:mm", Date(st.lookedAt))))
            }
            st.question?.let { q ->
                addView(text(SyncAskActivity.text(context, q)), verticalLp(MATCH_PARENT, WRAP_CONTENT))
                addView(tonalButton(getString(R.string.sync_answer)) {
                    startActivity(SyncAskActivity.intent(context, inst.id))
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            for (j in st.jobs) addView(jobRow(j, st.holds[j.key]), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(12)))
        if (st == null || st.paused != null) return
        state.addView(card(R.string.sync_passphrase_card) {
            val fine = st.passphrase == SyncStatus.Shared.YES
            val what = when (st.passphrase) {
                SyncStatus.Shared.YES -> R.string.sync_passphrase_yes
                SyncStatus.Shared.NO -> R.string.sync_passphrase_no
                SyncStatus.Shared.NOT_YET -> R.string.sync_passphrase_not_yet
            }
            addView(text(getString(what), if (fine) 13f else 15f, dim = fine))
            val button = passphraseButton(if (st.passphrase == SyncStatus.Shared.NO) R.string.sync_passphrase_set else R.string.sync_passphrase_change)
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(12)))
    }

    private fun passphraseButton(title: Int) = tonalButton(getString(title)) { PassphraseDialog.show(this) }

    private fun jobRow(j: AppSync.Job, hold: SyncHold?): View {
        val name = SyncNames.of(this, j, catalog)
        val why = getString(
            when (j.before?.outcome?.takeIf { hold == null }) {
                Applied.Outcome.UNAVAILABLE -> R.string.sync_job_unavailable
                Applied.Outcome.FAILED -> R.string.sync_job_failed
                Applied.Outcome.SKIPPED -> if (j.install) R.string.sync_job_skipped else R.string.sync_job_kept
                Applied.Outcome.TAKES_OTHERS -> R.string.sync_hold_ask
                null -> (hold ?: SyncHold.BUSY).text
            },
        )
        return text(getString(if (j.install) R.string.sync_job_install else R.string.sync_job_remove, name, why)).apply {
            setPadding(0, dp(8), 0, dp(8))
            if (hold != null && j.before?.outcome == null) return@apply
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener { menu(j, name) }
        }
    }

    private fun menu(j: AppSync.Job, name: String) {
        val actions = ArrayList<Pair<Int, () -> Unit>>()
        actions += R.string.sync_job_retry to { SyncEngine.retry(inst.id, j) }
        if (j.install && !j.isRepo) actions += R.string.sync_job_terminal to { openInTerminal(j, name) }
        if (j.before?.outcome != Applied.Outcome.SKIPPED) {
            actions += (if (j.install) R.string.sync_job_skip else R.string.sync_job_keep) to { SyncEngine.skip(inst.id, j) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, i -> actions[i].second() }
            .show()
    }

    /** The same install where the user sees and answers it. */
    private fun openInTerminal(j: AppSync.Job, name: String) {
        val family = DistroRegistry.forInstallation(inst)?.appFamily ?: return
        if (!Inventory.PACKAGE_NAME.matches(j.name)) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { AppCatalog.syncGuestFiles(applicationContext) } }
            val id = if (j.isApp) j.name else "pkg:${j.name}"
            startActivity(MainActivity.commandIntent(this@SyncActivity, inst.id, "bash ${AppCatalog.GUEST_DIR}/run.sh $family $id", name))
        }
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val KEY_TURN_ON = "turn_on"

        fun intent(context: Context, installId: String): Intent =
            Intent(context, SyncActivity::class.java).putExtra(EXTRA_ID, installId)
    }
}
