package me.phie.tawc.launcher

import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.text.inSpans
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.phie.tawc.PointerEmulation
import me.phie.tawc.R
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.Settings
import me.phie.tawc.TawcActivity
import me.phie.tawc.battery.BatteryActivity
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.keepass.KeePassActivity
import me.phie.tawc.keepass.KeePassXc
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.KeysStore
import me.phie.tawc.shortcuts.ProgramKeysActivity
import me.phie.tawc.sync.PassphraseDialog
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.terminal.SshFields
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.TerminalChoices
import me.phie.tawc.terminal.TerminalFields
import me.phie.tawc.terminal.TerminalLook
import me.phie.tawc.ui.Scaffold
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.GraphicsDropdown
import me.phie.tawc.ui.OverrideBlock
import me.phie.tawc.ui.plainIconButton
import me.phie.tawc.ui.pointerEmulationGroup
import me.phie.tawc.ui.keyboardButtonGroup
import me.phie.tawc.ui.startFullscreenGroup
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp
import java.io.File
import kotlin.coroutines.resume

/**
 * Edit a launcher entry's TAWC-side fields, or make a shortcut. Writes
 * only ever go to the [LauncherStore]; no `.desktop` file is touched.
 *
 * - A scanned entry shows each field's effective value. A field that
 *   differs from the scanned (packaged) one becomes an override, with a
 *   reset control beside it; a blank field falls back to the packaged
 *   value, shown as its hint. Toolbar Reset drops every override but
 *   hide state.
 * - A shortcut is edited from its store record with the same form,
 *   plus toolbar Delete (which also retires its home-screen pin). Add
 *   entry makes a new one.
 * - A website as an app ([WebApp]) is a shortcut too. Its form has the
 *   addresses, the browser and kiosk mode instead of the command and what
 *   belongs to it (variables, Terminal, Graphics: the browser's own), and
 *   gets its icon and name from the site ([WebApps.look]).
 * - Syncthing's tile is a website whose address TAWC knows: the same form
 *   without what is about the address, stored as overrides.
 * - An SSH connection ([me.phie.tawc.terminal.SshTile]) is a shortcut whose form has [SshFields]
 *   instead of the command. A program in a terminal has [TerminalFields]
 *   instead of what is about windows; so does the Terminal tile, whose
 *   choices the others follow.
 *
 * The widgets are read into an [EntryForm], which is the dirty check,
 * the reset controls' state and what Save writes. Form: Command
 * (required) + Name (blank = the command), environment variables
 * (exported at launch), Icon (a theme name or in-rootfs path with a live
 * preview, picked by [IconPickerActivity], or an image imported by
 * [IconImport] into the store), Terminal, graphics backend / pointer
 * emulation overrides, how the window starts, and whether it keeps the
 * screen on. One with a lock asks before it shows. Launched for result by [AppsPane];
 * RESULT_OK = rescan. Rotation is a handled config change (manifest),
 * so the form survives it.
 */
class EntryEditorActivity : TawcActivity() {

    /** What the form edits. */
    private sealed interface Target {
        /** A scanned entry, or a tile of TAWC's (Syncthing's with its
         *  [web] choices): the fields become overrides of its packaged
         *  values. */
        class Scanned(
            val entry: LauncherEntry,
            val web: WebApp? = null,
            val term: TerminalChoices? = null,
            override val locked: Boolean = false,
            val lockAgain: Boolean = false,
        ) : Target

        /** A store shortcut, or a new one when [id] is null. */
        class Shortcut(
            val id: String?,
            val fields: EntryFields,
            val secrets: SshSecrets = SshSecrets(),
            /** The entry machine last used, for an SSH connection. */
            val lastEntry: LauncherEntries.LastEntry? = null,
        ) : Target {
            override val locked get() = fields.locked == true
        }

        /** It has a lock of its own, which also guards this form. */
        val locked: Boolean
    }

    private val launcher by lazy { LauncherStore(this) }

    private lateinit var scaffold: Scaffold
    private lateinit var rootfs: File
    private var installId = ""

    private var target: Target? = null
    private val scannedEntry: LauncherEntry? get() = (target as? Target.Scanned)?.entry

    private lateinit var nameField: EditText
    private lateinit var execField: EditText
    private lateinit var iconField: EditText
    private lateinit var iconPreview: ImageView
    private lateinit var terminalCheckbox: CheckBox
    private lateinit var graphicsDropdown: GraphicsDropdown
    /** Shown while libhybris+zink is picked and the distro has no Mesa EGL. */
    private lateinit var zinkWarning: TextView
    private lateinit var pointerOverride: CheckBox
    private lateinit var envRows: LinearLayout
    private val envFields = ArrayList<Pair<EditText, EditText>>()
    private lateinit var saveButton: MaterialButton

    /** Per-field reset (scanned) / clear-image (shortcut icon) controls. */
    private val resets = HashMap<String, View>()

    /** Icon state not held by a widget: the store file in effect and an
     *  unsaved Load. The icon field is blank while either is set. */
    private var iconFile: String? = null
    private var pendingIcon: IconImport.Result? = null

    /** The radio pick, meaningful while the override box is checked. A
     *  website has no box: it starts from its own default, not from Settings. */
    private var pointerChoice: PointerEmulation = PointerEmulation.DEFAULT

    /** Null: a normal window. */
    private var fullscreenChoice: StartFullscreen? = null
    private lateinit var keepScreenOn: CheckBox
    private lateinit var keyboardAtStart: CheckBox
    /** Null: automatic. */
    private var keyboardButtonChoice: KeyboardButtonMode? = null
    /** What is about windows of programs, hidden for terminal entries too. */
    private lateinit var windowBlock: View
    /** For terminal entries only. */
    private lateinit var terminalFields: TerminalFields
    private lateinit var terminalBlock: View
    private lateinit var lock: CheckBox
    private lateinit var lockAgain: CheckBox
    /** The fingerprint or screen lock was given in this form. */
    private var unlocked = false
    /** What a terminal looks like without a choice of its own; null: the form is the Terminal tile's. */
    private var terminalAbove: TerminalLook? = TerminalLook()
    /** The program is Chromium-family ([ChromiumVulkan.isChromiumFamily]),
     *  for Graphics' Default and the old GPU checkbox. */
    private var chromium = false

    /** The form is a website's. */
    private var isWeb = false
    /** The form is an SSH connection's. */
    private var isSsh = false
    private var sshFields: SshFields? = null
    private val isTerminalTile get() = scannedEntry?.builtin == LauncherEntry.Builtin.TERM
    /** Syncthing's, whose address isn't the user's to set. */
    private val ownAddress get() = scannedEntry?.builtin != null
    private lateinit var installation: Installation
    private lateinit var urlField: EditText
    private lateinit var vpnField: EditText
    private lateinit var kiosk: CheckBox
    private lateinit var reload: CheckBox
    /** What the icon search is doing, or found out. */
    private lateinit var siteStatus: TextView
    private var browsers: List<LauncherEntry> = emptyList()
    /** Null: automatic. */
    private var browserChoice: String? = null
    private var iconFromSite = false
    /** The name the site gives itself, for a blank Name. */
    private var siteName: String? = null
    /** The addresses last asked for an icon. */
    private var asked: Pair<String, String?>? = null
    /** The addresses the present icon was found with. */
    private var iconOf: Pair<String, String?>? = null
    private var siteJob: Job? = null

    /** The form as loaded; the dirty check compares against it. */
    private var initial: EntryForm? = null

    private val iconLoader by lazy {
        IconLoader(lifecycleScope, (PREVIEW_DP * resources.displayMetrics.density).toInt())
    }
    private var previewJob: Job? = null

    private val pickIcon = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(IconPickerActivity.EXTRA_NAME)
            ?.takeIf { result.resultCode == RESULT_OK }
            ?.let { setIcon(it) }
    }

    private val loadIcon = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importIcon(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installId = intent?.getStringExtra(EXTRA_ID) ?: ""
        val inst = InstallationStore(this).load(installId) ?: return finish()
        installation = inst
        rootfs = launcher.rootfs(installId)
        val entryId = intent?.getStringExtra(EXTRA_ENTRY)
        // The screen goes up at once (a later setContentView misses the
        // system-bar insets); the form fills in once the entry loads.
        isWeb = intent?.getBooleanExtra(EXTRA_WEB, false) == true
        isSsh = intent?.getBooleanExtra(EXTRA_SSH, false) == true
        scaffold = buildChildScreen(
            getString(
                when {
                    isWeb && entryId == null -> R.string.web_title_new
                    isWeb -> R.string.web_title_edit
                    isSsh -> R.string.ssh_title_new
                    entryId == null -> R.string.editor_title_new
                    else -> R.string.editor_title_edit
                },
            ),
        )
        // ✕, not ←: leaving discards the form, so say so (Material's
        // full-screen dialog pattern). Unsaved changes confirm first.
        scaffold.toolbar.apply {
            navigationIcon = AppCompatResources.getDrawable(this@EntryEditorActivity, R.drawable.ic_close)
                ?.mutate()
                ?.apply { setTintList(controlTint()) }
            navigationContentDescription = getString(R.string.editor_close)
            setNavigationOnClickListener { requestClose() }
        }
        onBackPressedDispatcher.addCallback(this, discardGuard)
        setContentView(scaffold.root)
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { loadTarget(inst, entryId) }
            if (loaded == null) {
                Toast.makeText(this@EntryEditorActivity, R.string.shortcut_entry_gone, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            if (loaded.locked) {
                val name = when (loaded) {
                    is Target.Scanned -> loaded.entry.name
                    is Target.Shortcut -> loaded.fields.name
                }
                if (!askToUnlock(name ?: entryId.orEmpty())) return@launch finish()
            }
            target = loaded
            if (entryId != null && (loaded as? Target.Shortcut)?.fields?.ssh != null) {
                isSsh = true
                scaffold.toolbar.setTitle(R.string.ssh_title_edit)
            } else if (isTerminalTile) {
                terminalAbove = null
            }
            isWeb = isWeb || (loaded as? Target.Shortcut)?.fields?.web != null || (loaded as? Target.Scanned)?.web != null
            if (isWeb) {
                browsers = withContext(Dispatchers.IO) { WebApp.browsers(LauncherEntry.list(applicationContext, inst)) }
            }
            buildForm(loaded)
        }
    }

    private suspend fun askToUnlock(name: String): Boolean {
        if (!unlocked) {
            unlocked = suspendCancellableCoroutine { answer ->
                DistroLock.authenticate(this, getString(R.string.lock_prompt_title, name)) { answer.resume(it) }
            }
        }
        return unlocked
    }

    /** Runs [use], which takes the password of [last]'s tile, asking first if that is locked. */
    private fun whenUnlocked(last: LauncherEntries.LastEntry?, use: () -> Unit) {
        val name = last?.lockedAs ?: return use()
        lifecycleScope.launch { if (askToUnlock(name)) use() }
    }

    /** [entryId]'s target: a store shortcut by its key, else the merged
     *  scanned entry; null when gone. No id = a new shortcut. */
    private fun loadTarget(inst: Installation, entryId: String?): Target? {
        val store = launcher.load(installId)
        terminalAbove = TerminalLook.of(store?.fields(LauncherEntry.Builtin.TERM.id)?.term)
        val passwords by lazy { launcher.passwords(installId) }
        fun lastEntry() = store?.lastEntryMachine { passwords.get(it) }
        if (entryId == null) {
            val fields = EntryFields(web = if (isWeb) WebApp.NEW else null, terminal = true.takeIf { isSsh })
            return Target.Shortcut(null, fields, lastEntry = if (isSsh) lastEntry() else null)
        }
        LauncherEntry.Builtin.fromId(entryId)?.let { kind ->
            if (!kind.editable) return null
            val fields = store?.fields(entryId)
            val web = (fields?.web ?: WebApp.OWN).takeIf { kind == LauncherEntry.Builtin.SYNCTHING }
            return Target.Scanned(LauncherEntry.builtinIn(applicationContext, inst, kind), web, fields?.term, fields?.locked == true, fields?.lockAgain == true)
        }
        store?.shortcuts?.get(entryId)?.let {
            return if (it.ssh == null) Target.Shortcut(entryId, it) else Target.Shortcut(entryId, it, passwords.get(entryId), lastEntry())
        }
        return LauncherEntry.find(applicationContext, inst, entryId)
            ?.takeIf { it.source == LauncherEntry.Source.DESKTOP }
            ?.let {
                val fields = store?.fields(entryId)
                Target.Scanned(it, term = fields?.term, locked = fields?.locked == true, lockAgain = fields?.lockAgain == true)
            }
    }

    private fun buildForm(t: Target) {
        chromium = ChromiumVulkan.isChromiumFamily(
            rootfs,
            when (t) {
                is Target.Scanned -> t.entry.exec
                is Target.Shortcut -> t.fields.exec.orEmpty()
            },
        )
        val initial = when (t) {
            is Target.Scanned -> EntryForm.of(t.entry, chromium, Settings.graphicsBackend, t.web, t.term, t.locked, t.lockAgain)
            is Target.Shortcut ->
                EntryForm.of(t.fields, terminalDefault = t.id == null && !isWeb, chromium, Settings.graphicsBackend, t.secrets)
        }
        iconFile = initial.iconFile
        val pad = (16 * resources.displayMetrics.density).toInt()

        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // The other forms read these too, but don't show them.
        val program = if (isWeb || isSsh || isTerminalTile) LinearLayout(this) else form
        execField = addField(program, "exec", R.string.editor_field_exec, initial.exec, pad)
        if (isWeb) addSiteFields(form, initial.web, pad)
        if (isSsh) {
            val last = (t as? Target.Shortcut)?.lastEntry
            sshFields = SshFields(this, initial.ssh, initial.secrets, last?.login, { whenUnlocked(last, it) }) { revalidate() }.also {
                form.addView(it.view, verticalLp(MATCH_PARENT, WRAP_CONTENT))
            }
        }
        nameField = addField(form, "name", R.string.editor_field_name, initial.name, pad)
        addEnvSection(program, initial.env, pad)
        iconField = addIconRow(form, initial.icon, pad)
        val terminalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        terminalCheckbox = CheckBox(this).apply {
            text = getString(R.string.editor_field_terminal)
            isChecked = initial.terminal
            // The fallback glyph and Graphics' Default follow Terminal.
            setOnCheckedChangeListener { _, on ->
                if (::graphicsDropdown.isInitialized) graphicsDropdown.setDefault(graphicsDefault(on))
                refreshPreview(debounce = false)
                revalidate()
            }
        }
        terminalRow.addView(terminalCheckbox, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addReset(terminalRow, "terminal") { terminalCheckbox.isChecked = scannedEntry!!.packagedTerminal }
        program.addView(terminalRow, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        label(program, R.string.editor_graphics)
        graphicsDropdown = GraphicsDropdown(this, initial.graphics, graphicsDefault(initial.terminal)) {
            refreshZinkWarning()
            revalidate()
        }
        program.addView(graphicsDropdown.view, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        zinkWarning = TextView(this).apply {
            text = getString(R.string.editor_graphics_zink_no_mesa)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        program.addView(zinkWarning, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        refreshZinkWarning()
        val windows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        windowBlock = windows
        form.addView(windows, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        // Unchecked = the global setting; checking starts from it.
        pointerChoice = initial.pointer ?: Settings.pointerEmulation
        val pointers = pointerEmulationGroup(pointerChoice) { pointerChoice = it; revalidate() }
        if (isWeb) {
            label(windows, R.string.settings_pointer_emulation)
            windows.addView(pointers, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        } else {
            pointerOverride = addOverrideBlock(
                windows, R.string.editor_override_pointer_emulation, initial.pointer != null, pad, pointers,
            )
        }
        fullscreenChoice = initial.fullscreen
        label(windows, R.string.editor_start_fullscreen)
        windows.addView(
            startFullscreenGroup(fullscreenChoice) { fullscreenChoice = it; revalidate() },
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2),
        )
        keepScreenOn = CheckBox(this).apply {
            text = SpannableStringBuilder()
                .append(getString(R.string.editor_keep_screen_on))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(getString(R.string.editor_keep_screen_on_detail)) }
            isChecked = initial.keepScreenOn
            setOnCheckedChangeListener { _, _ -> revalidate() }
        }
        windows.addView(keepScreenOn, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        keyboardAtStart = CheckBox(this).apply {
            text = SpannableStringBuilder()
                .append(getString(R.string.editor_keyboard_at_start))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(getString(R.string.editor_keyboard_at_start_detail)) }
            isChecked = initial.keyboardAtStart
            setOnCheckedChangeListener { _, _ -> revalidate() }
        }
        windows.addView(keyboardAtStart, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        keyboardButtonChoice = initial.keyboardButton
        val keyboardButton = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            label(this, R.string.editor_keyboard_button)
            addView(
                keyboardButtonGroup(keyboardButtonChoice) { keyboardButtonChoice = it; revalidate() },
                verticalLp(MATCH_PARENT, WRAP_CONTENT),
            )
        }
        windows.addView(keyboardButton, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        terminalFields = TerminalFields(this, initial.term, terminalAbove, ends = isSsh || isTerminalTile) { revalidate() }
        terminalBlock = terminalFields.view
        form.addView(terminalBlock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val lockDetail = if (isTerminalTile) R.string.lock_tile_detail_terminal else R.string.lock_tile_detail
        lock = CheckBox(this).apply {
            text = SpannableStringBuilder()
                .append(getString(DistroLock.toggleLabel(this@EntryEditorActivity)))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(getString(lockDetail)) }
            isChecked = initial.locked
            setOnCheckedChangeListener { _, on ->
                lockAgain.isVisible = on
                revalidate()
                if (on) DistroLock.prepare(this@EntryEditorActivity) { ok -> if (!ok) isChecked = false }
            }
        }
        form.addView(lock, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        lockAgain = CheckBox(this).apply {
            text = SpannableStringBuilder()
                .append(getString(R.string.lock_again))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(getString(R.string.lock_again_detail)) }
            isChecked = initial.lockAgain
            isVisible = initial.locked
            setOnCheckedChangeListener { _, _ -> revalidate() }
        }
        form.addView(lockAgain, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2).apply { marginStart = pad * 2 })

        // Its own screen, which saves by itself; a new entry has no id yet.
        val savedId = when (t) {
            is Target.Scanned -> t.entry.id
            is Target.Shortcut -> t.id
        }
        tonalButton(getString(R.string.battery_title)) {
            startActivity(BatteryActivity.intent(this, installId, savedId, nameField.text.toString().ifBlank { initial.name }))
        }.takeIf { savedId != null }?.let { form.addView(it, verticalLp(WRAP_CONTENT, WRAP_CONTENT, bottomMargin = pad / 2)) }

        if (savedId != null && !isWeb && KeePassXc.runs(initial.exec)) {
            form.addView(
                tonalButton(getString(KeePassActivity.titleFor(this, installId))) { startActivity(KeePassActivity.intent(this, installId)) },
                verticalLp(WRAP_CONTENT, WRAP_CONTENT, bottomMargin = pad / 2),
            )
        }

        // What it asked for through the desktop portal (notes/shortcuts.md).
        val command = EntryLauncher.execArgv0(DesktopEntryFile.splitExec(initial.exec).command)
            ?.substringAfterLast('/')?.take(GlobalShortcuts.NAME_LENGTH)
        val allowed = command?.let { KeysStore.of(this, installId).load().of(it) }
        if (allowed != null && !isWeb && (allowed.shortcuts.isNotEmpty() || allowed.types)) {
            form.addView(
                tonalButton(getString(R.string.shortcut_edit)) {
                    startActivity(ProgramKeysActivity.edit(this, installId, allowed.name, nameField.text.toString().ifBlank { initial.name }))
                },
                verticalLp(WRAP_CONTENT, WRAP_CONTENT, bottomMargin = pad / 2),
            )
        }

        saveButton = primaryButton(getString(R.string.editor_save)) { save() }
        form.addView(saveButton, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        // Delete/Reset live in the toolbar, not as a big destructive
        // button next to Save; both confirm. Tinted manually —
        // MaterialToolbar doesn't tint menu-item icons, and the vectors'
        // own fill is white.
        val reset = t is Target.Scanned && t.entry.overridden.isNotEmpty()
        if (reset || (t is Target.Shortcut && t.id != null)) {
            scaffold.toolbar.menu.add(getString(if (reset) R.string.editor_reset else R.string.editor_delete)).apply {
                icon = AppCompatResources
                    .getDrawable(this@EntryEditorActivity, if (reset) R.drawable.ic_reset else R.drawable.ic_delete)
                    ?.mutate()
                    ?.apply { setTint(getColor(R.color.tawc_danger)) }
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                setOnMenuItemClickListener { confirmRemove(reset); true }
            }
        }

        scaffold.content.addView(
            ScrollView(this).apply { addView(form) },
            LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
        )
        this.initial = initial
        revalidate()
        refreshPreview(debounce = false)
    }

    /** The widgets' current values. */
    private fun form() = EntryForm(
        exec = execField.text.toString(),
        name = nameField.text.toString(),
        icon = iconField.text.toString(),
        iconFile = iconFile,
        pendingIcon = pendingIcon,
        terminal = terminalCheckbox.isChecked,
        env = envFields.map { (k, v) -> k.text.toString().trim() to v.text.toString() }
            .filter { (k, v) -> k.isNotEmpty() || v.isNotEmpty() },
        graphics = graphicsDropdown.value,
        pointer = pointerChoice.takeIf { isWeb || pointerOverride.isChecked },
        fullscreen = fullscreenChoice,
        keepScreenOn = keepScreenOn.isChecked,
        keyboardAtStart = keyboardAtStart.isChecked,
        keyboardButton = keyboardButtonChoice,
        web = if (isWeb) site() else null,
        term = terminalFields.choices,
        ssh = sshFields?.tile,
        secrets = sshFields?.secrets ?: SshSecrets(),
        locked = lock.isChecked,
        lockAgain = lock.isChecked && lockAgain.isChecked,
    )

    /** The website as typed; [WebApp.normalize]d on Save. */
    private fun site() = WebApp(
        url = urlField.text.toString().trim(),
        vpnUrl = vpnField.text.toString().trim().ifEmpty { null },
        browser = browserChoice,
        kiosk = kiosk.isChecked,
        siteIcon = iconFromSite && (iconFile != null || pendingIcon != null),
        reload = reload.isChecked,
    )

    /** [site] with whole addresses, or null while one of them can't be one. */
    private fun WebApp.checked(): WebApp? {
        val url = WebApp.normalize(url) ?: return null
        return copy(url = url, vpnUrl = vpnUrl?.let { WebApp.normalize(it) ?: return null })
    }

    /**
     * ```
     * Address               [ example.com ]
     * Address on a VPN      [             ]
     * Browser               [ Automatic (Zen Browser) v ]
     * [x] Only the website
     * [ ] Reload after a pause                  only with Firefox or Zen
     * ```
     */
    private fun addSiteFields(form: LinearLayout, web: WebApp?, pad: Int) {
        // Read like the others, but not shown.
        val addresses = if (ownAddress) LinearLayout(this) else form
        fun address(labelRes: Int, value: String?, hintRes: Int, detailRes: Int?): EditText {
            label(addresses, labelRes)
            val edit = EditText(this).apply {
                setText(value.orEmpty())
                isSingleLine = true
                setHint(hintRes)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                doAfterTextChanged { error = null; revalidate() }
                setOnFocusChangeListener { _, focused ->
                    if (focused) return@setOnFocusChangeListener
                    val typed = text.toString()
                    if (typed.isNotBlank() && WebApp.normalize(typed) == null) error = getString(R.string.web_address_invalid)
                    lookAtSite(byItself = true)
                }
            }
            addresses.addView(edit, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = if (detailRes == null) pad / 2 else 0))
            detailRes?.let {
                addresses.addView(detail(getString(it)), verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
            }
            return edit
        }
        urlField = address(R.string.web_address, web?.url, R.string.web_address_hint, null)
        vpnField = address(R.string.web_vpn_address, web?.vpnUrl, R.string.web_vpn_hint, R.string.web_vpn_detail)
        iconFromSite = web?.siteIcon == true
        asked = web?.checked()?.let { it.url to it.vpnUrl }
        iconOf = asked

        browserChoice = web?.browser
        if (browsers.isEmpty()) {
            form.addView(detail(getString(R.string.web_no_browser)), verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        } else {
            label(form, R.string.web_browser)
            val auto = WebApps.browserFor(rootfs, browsers, installId, null)!!
            val items = buildList<ChoiceDropdown.Item<String?>> {
                add(ChoiceDropdown.Item(null, getString(R.string.web_browser_auto, auto.name), getString(R.string.web_browser_auto_detail)))
                for (b in browsers) add(ChoiceDropdown.Item(b.id, b.name))
                browserChoice?.let { id -> if (browsers.none { it.id == id }) add(ChoiceDropdown.Item(id, id)) }
            }
            val dropdown = ChoiceDropdown(this, items, browserChoice) { browserChoice = it; showReload(); revalidate() }
            form.addView(dropdown.view, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        }

        fun check(titleRes: Int, detailRes: Int, checked: Boolean) = CheckBox(this).apply {
            text = SpannableStringBuilder()
                .append(getString(titleRes))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(getString(detailRes)) }
            isChecked = checked
            setOnCheckedChangeListener { _, _ -> revalidate() }
            form.addView(this, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        }
        kiosk = check(R.string.web_kiosk, R.string.web_kiosk_detail, web?.kiosk == true)
        reload = check(R.string.web_reload, R.string.web_reload_detail, web?.reload == true)
        showReload()
    }

    /** Only Firefox and Zen can load a page again by themselves. The choice is kept for them. */
    private fun showReload() {
        val browser = WebApps.browserFor(rootfs, browsers, installId, browserChoice)
        reload.isVisible = browser != null && WebApp.kindOf(rootfs, browser.exec) == WebApp.Kind.GECKO
    }

    private fun detail(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    }

    /**
     * Ask the website for its icon and name. [byItself]: an address was
     * typed; only when it is another one, and no icon of the user's own is set.
     */
    private fun lookAtSite(byItself: Boolean) {
        val web = site().checked() ?: return
        if (byItself) {
            if (asked == web.url to web.vpnUrl) return
            if (iconField.text.isNotBlank() || ((iconFile != null || pendingIcon != null) && !iconFromSite)) return
        }
        asked = web.url to web.vpnUrl
        siteStatus.text = getString(R.string.web_icon_searching)
        siteStatus.visibility = View.VISIBLE
        siteJob?.cancel()
        siteJob = lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { WebApps.look(applicationContext, installId, web) }.getOrNull() }
            siteName = found?.name
            val icon = found?.icon
            if (icon != null) {
                iconField.setText("")
                pendingIcon = IconImport.Result(icon, WebApps.iconSlug(web))
                iconFile = null
                iconFromSite = true
                iconOf = web.url to web.vpnUrl
                siteStatus.visibility = View.GONE
            } else {
                siteStatus.text = getString(if (found == null) R.string.web_icon_unreachable else R.string.web_icon_none)
            }
            revalidate()
            refreshPreview(debounce = false)
        }
    }

    /** What Graphics' Default is for this program; a terminal tab never
     *  takes the Chromium route. */
    private fun graphicsDefault(terminal: Boolean) =
        GraphicsDropdown.defaultFor(this, chromium && !terminal, Settings.graphicsBackend)

    private fun refreshZinkWarning() {
        val zink = graphicsDropdown.value == GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS_ZINK)
        zinkWarning.visibility = if (zink && !ZinkGpu.ready(rootfs)) View.VISIBLE else View.GONE
    }

    private fun isDirty() = initial.let { it != null && it != form() }

    /** An [OverrideBlock] added to [form]. Returns its checkbox. */
    private fun addOverrideBlock(form: LinearLayout, labelRes: Int, checked: Boolean, margin: Int, group: View): CheckBox {
        val block = OverrideBlock(this, getString(labelRes), checked, group) { revalidate() }
        form.addView(block.view, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = margin))
        return block.box
    }

    /** A reset control for [field] at the end of [row], shown by
     *  [revalidate] while the field differs from the packaged value.
     *  Shortcuts get one for the icon only, clearing an image. */
    private fun addReset(row: LinearLayout, field: String, onClick: () -> Unit) {
        val scanned = target is Target.Scanned
        val clearImage = field == "icon" && !scanned
        if (!scanned && !clearImage) return
        val btn = plainIconButton(
            if (clearImage) R.drawable.ic_close else R.drawable.ic_reset,
            getString(if (clearImage) R.string.editor_icon_clear else R.string.editor_field_reset),
        ) { onClick(); revalidate() }
        btn.visibility = View.GONE
        resets[field] = btn
        row.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    private fun label(form: LinearLayout, labelRes: Int) {
        form.addView(
            TextView(this).apply { text = getString(labelRes); textSize = 14f },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
    }

    /** Label + single-line EditText with a reset control beside it. A
     *  scanned entry's packaged value is the hint. */
    private fun addField(form: LinearLayout, field: String, labelRes: Int, value: String, pad: Int): EditText {
        label(form, labelRes)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val edit = EditText(this).apply {
            setText(value)
            isSingleLine = true
            scannedEntry?.let { hint = it.packagedValue(field) }
            doAfterTextChanged { revalidate() }
        }
        row.addView(edit, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addReset(row, field) { edit.setText(scannedEntry!!.packagedValue(field)) }
        form.addView(row, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        return edit
    }

    /**
     * ```
     * Icon
     * [preview]  [ field ............ ✕ ] ↺
     *            [ Select ]  [ Load ]
     * ```
     */
    private fun addIconRow(form: LinearLayout, value: String, pad: Int): EditText {
        label(form, R.string.editor_field_icon)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val previewPx = (PREVIEW_DP * resources.displayMetrics.density).toInt()
        iconPreview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        row.addView(iconPreview, LinearLayout.LayoutParams(previewPx, previewPx).also {
            it.marginEnd = pad
            it.topMargin = pad / 4
        })

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val field = TextInputEditText(this).apply {
            setText(value)
            isSingleLine = true
            // Icon names aren't words; no spellcheck squiggles.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // As tall as the ✕, so the row doesn't jump when it shows.
            minHeight = (48 * resources.displayMetrics.density).toInt()
            doAfterTextChanged {
                // A name replaces an image.
                if (!it.isNullOrEmpty()) clearIconImage()
                revalidate()
                refreshPreview(debounce = true)
            }
        }
        // Box-less, so it reads like the plain fields above; the layout
        // is only here for the clear (✕) end icon.
        val layout = TextInputLayout(this).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
            isHintEnabled = false
            endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
            addView(field)
        }
        val fieldRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fieldRow.addView(layout, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addReset(fieldRow, "icon") {
            clearIconImage()
            setIcon(scannedEntry?.packagedValue("icon").orEmpty())
        }
        column.addView(fieldRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(tonalButton(getString(R.string.editor_icon_select)) {
            pickIcon.launch(Intent(this, IconPickerActivity::class.java).putExtra(IconPickerActivity.EXTRA_ID, installId))
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = pad / 2 })
        buttons.addView(tonalButton(getString(R.string.editor_icon_load)) {
            loadIcon.launch(arrayOf("image/*"))
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        column.addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        if (isWeb && !ownAddress) {
            column.addView(
                tonalButton(getString(R.string.web_icon_get)) {
                    if (site().checked() == null) urlField.error = getString(R.string.web_address_invalid) else lookAtSite(byItself = false)
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
            )
            siteStatus = detail("").apply { visibility = View.GONE }
            column.addView(siteStatus, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        row.addView(column, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        form.addView(row, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        return field
    }

    private fun clearIconImage() {
        iconFile = null
        pendingIcon = null
        iconFromSite = false
    }

    /** Put [value] in the icon field (a non-empty one replaces an image). */
    private fun setIcon(value: String) {
        iconField.setText(value)
        iconField.setSelection(value.length)
        refreshPreview(debounce = false)
    }

    /** Show what the launcher grid would draw: the image in effect, else
     *  the resolved Icon value (blank on a scanned entry = packaged),
     *  else the same fallback glyph. */
    private fun refreshPreview(debounce: Boolean) {
        if (!::iconPreview.isInitialized || !::terminalCheckbox.isInitialized) return
        val fallback = scannedEntry?.builtin?.iconRes
            ?: if (terminalCheckbox.isChecked) R.drawable.ic_terminal_fallback else R.drawable.ic_app_fallback
        val pending = pendingIcon
        val stored = iconFile?.let { File(launcher.iconsDir(installId), it).path }
        val value = iconField.text.toString().ifBlank { scannedEntry?.packagedValue("icon").orEmpty() }
        val rootfsPath = rootfs.absolutePath
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            if (debounce) delay(PREVIEW_DEBOUNCE_MS)
            if (pending != null) {
                val bmp = withContext(Dispatchers.IO) {
                    BitmapFactory.decodeByteArray(pending.bytes, 0, pending.bytes.size)?.let { IconShape.round(it, iconPreview.width) }
                }
                // A null tag makes an in-flight loader completion stale.
                iconPreview.tag = null
                if (bmp != null) iconPreview.setImageBitmap(bmp) else iconPreview.setImageResource(fallback)
                return@launch
            }
            val path = stored ?: if (value.isBlank()) "" else withContext(Dispatchers.IO) {
                runCatching { NativeBridge.nativeResolveIcon(rootfsPath, value) }.getOrDefault("")
            }
            iconLoader.load(path, iconPreview, fallback)
        }
    }

    /** Read a picked image as PNG ([IconImport]); it lands in the store
     *  on Save. Failure leaves the icon as it was. */
    private fun importIcon(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { IconImport.import(this@EntryEditorActivity, uri, File(cacheDir, "icon-import")) }
            }
            result.onSuccess { r ->
                siteJob?.cancel()
                pendingIcon = r
                iconFile = null
                iconFromSite = false
                iconField.setText("")
                revalidate()
                refreshPreview(debounce = false)
            }.onFailure {
                Toast.makeText(
                    this@EntryEditorActivity,
                    getString(R.string.editor_icon_import_failed, it.message),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * ```
     * Environment variables
     * [ NAME      ] [ value          ] ✕
     * [ + Add ]
     * ```
     */
    private fun addEnvSection(form: LinearLayout, env: List<Pair<String, String>>, pad: Int) {
        label(form, R.string.editor_field_env)
        envRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        form.addView(envRows, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        for ((k, v) in env) addEnvRow(k, v)
        form.addView(
            tonalButton(getString(R.string.editor_env_add)) { addEnvRow("", "").first.requestFocus() }.apply {
                icon = AppCompatResources.getDrawable(this@EntryEditorActivity, R.drawable.ic_add)
                iconTint = ColorStateList.valueOf(getColor(R.color.tawc_on_tonal))
            },
            verticalLp(WRAP_CONTENT, WRAP_CONTENT, bottomMargin = pad),
        )
    }

    /** One `[name] [value] ✕` row; returns its two fields. */
    private fun addEnvRow(name: String, value: String): Pair<EditText, EditText> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun field(text: String, hintRes: Int) = EditText(this).apply {
            setText(text)
            hint = getString(hintRes)
            isSingleLine = true
            // Variable names and values aren't words.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            doAfterTextChanged { revalidate() }
        }
        val key = field(name, R.string.editor_env_name_hint)
        val value = field(value, R.string.editor_env_value_hint)
        row.addView(key, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(value, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(plainIconButton(R.drawable.ic_close, getString(R.string.editor_env_remove)) {
            envRows.removeView(row)
            envFields.removeAll { it.first === key }
            revalidate()
        })
        envRows.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return (key to value).also { envFields += it }
    }

    /** Flag [form]'s bad env names on their rows; true when none. */
    private fun validateEnv(form: EntryForm): Boolean {
        val bad = form.badEnvNames()
        for ((k, _) in envFields) {
            val name = k.text.toString().trim()
            k.error = when {
                name !in bad -> null
                DesktopEntryFile.isValidEnvName(name) -> getString(R.string.editor_env_duplicate)
                else -> getString(R.string.editor_env_invalid)
            }
        }
        return bad.isEmpty()
    }

    /** Reset controls, hints, Save and the back guard from the form. */
    private fun revalidate() {
        if (!::saveButton.isInitialized) return
        val form = form()
        fun show(field: String, on: Boolean) {
            resets[field]?.visibility = if (on) View.VISIBLE else View.GONE
        }
        when (val t = target!!) {
            is Target.Scanned -> {
                // Same computation as Save: a control shows while the
                // field would be written as an override.
                val o = form.overrides(t.entry, EntryFields())
                show("name", o.name != null)
                show("exec", o.exec != null)
                show("icon", form.hasImage || o.icon != null)
                show("terminal", o.terminal != null)
                nameField.hint = t.entry.packagedValue("name")
                iconField.hint = if (form.hasImage) getString(R.string.editor_icon_imported) else t.entry.packagedValue("icon")
            }
            is Target.Shortcut -> {
                show("icon", form.hasImage)
                nameField.hint = if (isWeb) defaultSiteName() else form.ssh?.defaultName ?: form.exec.trim()
                iconField.hint = if (form.hasImage) getString(R.string.editor_icon_imported) else null
            }
        }
        windowBlock.isVisible = !form.terminal
        terminalBlock.isVisible = form.terminal
        val envOk = validateEnv(form)
        val runnable = when {
            target is Target.Scanned -> true
            isWeb -> form.web?.checked() != null
            form.ssh != null -> form.ssh.isComplete
            else -> form.exec.isNotBlank()
        }
        saveButton.isEnabled = runnable && envOk
    }

    /** What a website is called when Name is blank. */
    private fun defaultSiteName(): String? =
        siteName ?: WebApp.normalize(urlField.text.toString())?.let { WebApp.nameFor(it) }

    /** The form to store: a website's whole addresses, its name, and the
     *  command that starts it in a TAWC from before websites. The same for
     *  an SSH connection. */
    private fun toStore(form: EntryForm): EntryForm {
        form.ssh?.let { ssh ->
            return form.copy(name = form.name.trim().ifEmpty { ssh.defaultName }, exec = ssh.plainCommand(), terminal = true)
        }
        val web = form.web?.checked() ?: return form
        val browser = WebApps.browserFor(rootfs, browsers, installId, web.browser)
        return form.copy(
            web = web,
            name = form.name.trim().ifEmpty { defaultSiteName().orEmpty() },
            exec = WebApp.plainCommand(browser?.exec, browser?.let { WebApp.kindOf(rootfs, it.exec) }, web.url),
        )
    }

    /** On from the start: switched on at the first change it would come
     *  before the keyboard's own, and Back asked to discard instead of
     *  hiding the keyboard (Android 16+). */
    private val discardGuard = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = requestClose()
    }

    /** Close, confirming first when that would discard changes. */
    private fun requestClose() {
        if (!isDirty()) {
            finish()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setMessage(R.string.editor_discard_confirm)
            .setPositiveButton(R.string.editor_discard) { _, _ -> finish() }
            .setNegativeButton(R.string.editor_keep_editing, null)
            .show()
        neutralNegative(dialog)
    }

    /** Neutral negative button, as on the app's other confirms. */
    private fun neutralNegative(dialog: AlertDialog) {
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { btn ->
            btn.setTextColor(MaterialColors.getColor(btn, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
    }

    private fun controlTint(): ColorStateList? = TypedValue().let {
        theme.resolveAttribute(androidx.appcompat.R.attr.colorControlNormal, it, true)
        if (it.resourceId != 0) getColorStateList(it.resourceId) else ColorStateList.valueOf(it.data)
    }

    /** Write the form to the store: an override of a scanned entry, the
     *  shortcut being edited, or a new `tawc:app:` shortcut. */
    private fun save() {
        val t = target ?: return
        val form = toStore(form())
        saveButton.isEnabled = false
        var saved: String? = null
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    launcher.update(installId, form.pendingIcon?.let { it.bytes to it.slug }) { store, newIcon ->
                        when (t) {
                            is Target.Scanned ->
                                store.withOverride(t.entry.id, form.overrides(t.entry, store.overrides[t.entry.id] ?: EntryFields(), newIcon))
                            is Target.Shortcut -> {
                                val id = t.id ?: store.newShortcutId(form.name.trim().ifEmpty { form.exec.trim() })
                                saved = id
                                store.withShortcut(id, form.shortcut(store.shortcuts[id] ?: EntryFields(), newIcon))
                                    .let { if (form.ssh?.hasEntry == true) it.copy(lastEntry = id) else it }
                            }
                        }
                    }.also { written ->
                        if (written != null && isWeb) saved?.let(::afterSiteSaved)
                        if (written != null && form.ssh != null) saved?.let { afterSshSaved(it, form.secrets) }
                        if (written != null && ownAddress) runCatching { WebApps.refreshPin(applicationContext, installation, scannedEntry!!.id) }
                    }
                }
            }
            val written = result.getOrNull()
            if (written != null) {
                setResult(RESULT_OK)
                // Whoever locks it may still open it now.
                if (form.locked) (saved ?: scannedEntry?.id)?.let { DistroLock.grantTile(installId, it) }
                val ask = !form.secrets.isEmpty && withContext(Dispatchers.IO) { SyncEngine.needsPassphrase(installId) }
                if (ask) PassphraseDialog.show(this@EntryEditorActivity) { finish() } else finish()
                return@launch
            }
            val message = result.exceptionOrNull()?.let { getString(R.string.editor_save_failed, it.message) }
                ?: getString(R.string.editor_delete_failed)
            Toast.makeText(this@EntryEditorActivity, message, Toast.LENGTH_LONG).show()
            revalidate()
        }
    }

    /** Its icon on Android's home screen follows; one still missing is looked for. */
    private fun afterSiteSaved(id: String) {
        runCatching {
            WebApps.refreshPin(applicationContext, installation, id)
            LauncherEntry.find(applicationContext, installation, id)
                ?.let { WebApps.fetchMissingIcon(applicationContext, installation, it, replace = it.web?.siteIcon == true && iconOf != it.web.url to it.web.vpnUrl) }
        }
    }

    private fun afterSshSaved(id: String, secrets: SshSecrets) {
        val ok = runCatching { launcher.passwords(installId).set(id, secrets) }
            .onFailure { Log.w("tawc", "ssh: saving passwords failed: $it") }.isSuccess
        SyncEngine.kick()
        if (!ok) runOnUiThread { Toast.makeText(applicationContext, R.string.ssh_password_not_saved, Toast.LENGTH_LONG).show() }
        runCatching { WebApps.refreshPin(applicationContext, installation, id) }
    }

    /** Reset (drop a scanned entry's overrides, keeping hide state) or
     *  Delete (a shortcut, retiring its pin). */
    private fun confirmRemove(reset: Boolean) {
        val id = when (val t = target) {
            is Target.Scanned -> t.entry.id
            is Target.Shortcut -> t.id ?: return
            null -> return
        }
        val label = nameField.text.toString().ifBlank { scannedEntry?.name?.ifBlank { null } ?: (if (isWeb) defaultSiteName() else execField.text.toString().ifBlank { null }) ?: id }
        val dialog = AlertDialog.Builder(this)
            .setMessage(getString(if (reset) R.string.editor_reset_confirm else R.string.editor_delete_confirm, label))
            .setPositiveButton(if (reset) R.string.editor_reset else R.string.editor_delete) { _, _ -> remove(id, reset) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // Red Delete, as on the app's other confirms.
        if (!reset) dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.tawc_danger))
        neutralNegative(dialog)
    }

    private fun remove(id: String, reset: Boolean) {
        lifecycleScope.launch {
            val written = withContext(Dispatchers.IO) {
                val w = runCatching {
                    launcher.update(installId) { store, _ -> if (reset) store.withoutOverrides(id) else store.withoutShortcut(id) }
                }.getOrNull()
                if (w != null && !reset) {
                    runCatching {
                        EntryShortcuts.disablePin(applicationContext, installId, id, getString(R.string.shortcut_entry_deleted))
                    }
                }
                w
            }
            if (written == null) {
                Toast.makeText(this@EntryEditorActivity, R.string.editor_delete_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            setResult(RESULT_OK)
            finish()
        }
    }

    companion object {
        /** Installation id. */
        const val EXTRA_ID = "id"

        /** [LauncherEntry.id] to edit; absent = new shortcut. */
        const val EXTRA_ENTRY = "entry"

        /** With no [EXTRA_ENTRY]: a new website instead of a command. */
        const val EXTRA_WEB = "web"

        /** With no [EXTRA_ENTRY]: a new SSH connection instead of a command. */
        const val EXTRA_SSH = "ssh"

        /** Icon preview edge, close to the launcher grid's icon. */
        private const val PREVIEW_DP = 48f

        private const val PREVIEW_DEBOUNCE_MS = 250L
    }
}
