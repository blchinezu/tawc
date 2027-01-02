package me.phie.tawc.pages

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.SplitScreen
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.keepass.KeePassActivity
import me.phie.tawc.keepass.KeePassXc
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.DefaultBrowser
import me.phie.tawc.launcher.DesktopEntryFile
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.EntryShortcuts
import me.phie.tawc.launcher.IconImport
import me.phie.tawc.launcher.IconPickerActivity
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.launcher.TileEdit
import me.phie.tawc.launcher.TileGroup
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.launcher.pickGroup
import me.phie.tawc.levels.Chain
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.Levels
import me.phie.tawc.levels.TileKind
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.location.PhoneLocation
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.KeysStore
import me.phie.tawc.shortcuts.ProgramKeysActivity
import me.phie.tawc.sync.PassphraseDialog
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.terminal.SshFields
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.TerminalLook
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.FlowRow
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.QuickButton
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pick
import me.phie.tawc.ui.quickRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.ui.type

private const val TAG = "tawc"

/** Saving outlives the page it was tapped on. */
internal val saving = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** What a new tile can be. */
enum class NewTile { WEBSITE, SSH, COMMAND }

/** A tile and all that its page needs to know. */
private class Tile(
    val inst: Installation,
    val entry: LauncherEntry,
    val fields: EntryFields,
    val groups: List<TileGroup>,
    val chain: Chain,
    /** For a website. */
    val browsers: List<LauncherEntry>,
    val browser: LauncherEntry?,
    val browserReloads: Boolean,
    val secrets: SshSecrets,
    /** For a terminal: what counts without a choice of its own; null for the Terminal tile. */
    val above: TerminalLook?,
    /** The program's name in [KeysStore], if it was given anything there. */
    val keys: String?,
    /** Whether it may see where the phone is; null: it never asked. */
    val location: Boolean?,
) {
    val builtin get() = entry.builtin
    val isSite get() = builtin == LauncherEntry.Builtin.SYNCTHING || fields.web != null
    val web: WebApp get() = fields.web ?: WebApp.OWN
    val name get() = entry.name.ifEmpty { entry.id }

    /** Which rows there are. */
    val shape: Any
        get() = listOf(
            inst.label, builtin, entry.source, entry.iconPath, entry.name, isSite, browserReloads, fields.ssh != null, fields.ssh?.vpn != null,
            chain.kind, fields.locked == true, keys, location != null, KeePassXc.runs(entry.exec), entry.browser, entry.overridden.isNotEmpty(), fields.env.isNullOrEmpty(),
        )
}

/** One app: opening it, what it is, how it runs and how it is locked (notes/home.md). A change counts at once. */
class AppPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private val id = route.b
    private val store = LauncherStore(host.activity)
    private lateinit var scroll: PageColumn
    private var tile: Tile? = null
    private var shape: Any? = null

    /** The fingerprint or lock password was given on this page. */
    private var unlocked = false
    private var asking = false

    private var run: RunPageRows? = null
    /** Sets each row's value from the tile as it is now. */
    private val values = ArrayList<(Tile) -> Unit>()
    private var uninstall: Row? = null
    private var uninstallCommand: String? = null

    private val askBrowser: ActivityResultLauncher<Intent> = asks("browser", ActivityResultContracts.StartActivityForResult()) {
        actions.reportBrowser()
        load()
    }
    private val actions: TileActions = TileActions(activity, scope, { askBrowser.launch(it) }, null, { distro, e -> open(GroupPage.fresh(distro, tile = e.id)) }) { open(Route(Route.Kind.LOG, it.toString())) }

    private var look: IconSheet? = null
    private val pickIcon = asks("icon", ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(IconPickerActivity.EXTRA_NAME)?.let { look?.named(it) }
    }
    private val loadIcon = asks("image", ActivityResultContracts.OpenDocument()) { uri -> uri?.let { look?.imported(it) } }

    override fun create(): View {
        scroll = column()
        if (hasBack) scroll.add(topBar(""))
        scope.launch { levelChanges().collectLatest { loadNow() } }
        return scroll
    }

    override fun onShow() {
        if (tile != null) load()
    }

    private fun load() {
        scope.launch { loadNow() }
    }

    private suspend fun loadNow() {
        val inst = InstallationStore(context).load(distro)?.takeIf { it.state == Installation.State.READY && DistroLock.allows(context, it) }
        val chain = inst?.let { Levels.load(context, Level.Tile(distro, id)) }
        val now = if (chain == null) null else withContext(Dispatchers.IO) { read(inst, chain) }
        if (now == null) return host.drop(route)
        if (now.fields.locked == true && !unlocked) return unlock(now)
        tile = now
        if (now.shape != shape) {
            shape = now.shape
            build(now)
        }
        run?.show(now.chain)
        values.forEach { it(now) }
    }

    /** Its lock guards its settings too, also while it is open. */
    private fun unlock(t: Tile) {
        if (asking) return
        asking = true
        DistroLock.authenticate(activity, str(R.string.lock_prompt_title, t.name)) { ok ->
            asking = false
            if (!ok) return@authenticate host.drop(route)
            unlocked = true
            load()
        }
    }

    private fun read(inst: Installation, chain: Chain): Tile? {
        val kept = store.load(distro) ?: return null
        val builtin = LauncherEntry.Builtin.fromId(id)
        val entry = if (builtin != null) {
            LauncherEntry.builtinIn(context, inst, builtin, kept).takeIf { builtin.editable } ?: return null
        } else {
            LauncherEntry.find(context, inst, id) ?: return null
        }
        val fields = kept.fields(id) ?: EntryFields()
        val rootfs = store.rootfs(distro)
        val site = builtin == LauncherEntry.Builtin.SYNCTHING || fields.web != null
        val browsers = if (site) WebApp.browsers(LauncherEntry.list(context, inst)) else emptyList()
        val browser = if (site) WebApps.browserFor(rootfs, browsers, distro, fields.web?.browser) else null
        val allowed = if (site || fields.ssh != null) null else GlobalShortcuts.programOf(entry.exec)?.let { KeysStore.of(context, distro).load().of(it) }
        return Tile(
            inst, entry, fields, kept.allGroups, chain, browsers, browser,
            browserReloads = browser != null && WebApp.kindOf(rootfs, browser.exec) == WebApp.Kind.GECKO,
            secrets = if (fields.ssh != null) store.passwords(distro).get(id) else SshSecrets(),
            above = if (builtin == LauncherEntry.Builtin.TERM) null else TerminalLook.of(kept.fields(LauncherEntry.Builtin.TERM.id)?.term),
            keys = allowed?.takeIf { it.shortcuts.isNotEmpty() || it.types }?.name,
            location = allowed?.location,
        )
    }

    // ---- the page -----------------------------------------------------------

    private fun build(t: Tile) {
        values.clear()
        scroll.column.removeAllViews()
        val builtin = t.builtin
        scroll.add(topBar("").action(context.iconButton(R.drawable.sym_more_vert, str(R.string.app_more)) { v -> tile?.let { actions.menu(v, distro, it.entry) } }))
        scroll.add(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(4))
            addView(AppIcon(context, AppIcons.LARGE).show(t.entry))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = t.name
                    look(24f, look.ink, 700)
                    letterSpacing = -0.01f
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                })
                addView(TextView(context).apply {
                    text = str(R.string.app_kind_in, str(kindName(t)), DistroRegistry.displayLabel(t.inst))
                    look(14.5f, look.muted)
                })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(16) })
        })
        scroll.add(
            context.quickRow(
                QuickButton(context, R.drawable.sym_play_arrow, str(R.string.app_open)) { tile?.let { actions.launch(distro, it.entry) } },
                SplitScreen.offer(activity)?.let { QuickButton(context, R.drawable.sym_splitscreen_right, str(R.string.app_split)) { tile?.let { actions.launch(distro, it.entry, beside = true) } } },
                QuickButton(context, R.drawable.sym_home, str(R.string.app_home)) { tile?.let { actions.pin(distro, it.entry) } }.takeIf { builtin == null || builtin.pinnable },
                QuickButton(context, R.drawable.sym_edit, str(R.string.app_look)) { tile?.let { IconSheet(it).show() } },
            ),
            14,
        )

        about(t)
        if (t.chain.kind == TileKind.TERMINAL) terminal(t)

        scroll.add(context.label(str(R.string.app_how)))
        run = RunPageRows(this, context, Level.Tile(distro, id), ::open).also { scroll.add(it.group) }

        safety(t)
        onApps()
        remove(t)
    }

    private fun kindName(t: Tile): Int = when {
        t.builtin == LauncherEntry.Builtin.TERM -> R.string.app_kind_terminal
        t.isSite -> R.string.app_kind_website
        t.fields.ssh != null -> R.string.app_kind_ssh
        t.entry.source == LauncherEntry.Source.SHORTCUT -> R.string.app_kind_command
        t.entry.browser -> R.string.app_kind_browser
        else -> R.string.app_kind_program
    }

    /** A row that shows what [value] gives for the tile as it is. */
    private fun live(row: Row, value: Row.(Tile) -> Unit): Row = row.also { values += { t -> it.value(t) } }

    private fun about(t: Tile) {
        when {
            t.isSite -> {
                scroll.add(context.label(str(R.string.app_this_website)))
                scroll.add(site(t))
                if (t.browser == null) scroll.add(context.note(str(R.string.web_no_browser), context.look.warn).apply { setPadding(dp(6), dp(8), dp(6), 0) })
            }
            t.fields.ssh != null -> {
                scroll.add(context.label(str(R.string.app_this_connection)))
                val edit = { open(Route(Route.Kind.APP, distro, id, NewTile.SSH.name)) }
                scroll.add(
                    context.group(
                        live(context.row(str(R.string.app_machine), icon = R.drawable.sym_dns, go = true) { edit() }) { detail = it.fields.ssh?.direct?.command },
                        live(context.row(str(R.string.app_through), icon = R.drawable.sym_router, go = true) { edit() }) { detail = it.fields.ssh?.direct?.entry ?: str(R.string.app_through_none) },
                        live(context.row(str(R.string.ssh_password), icon = R.drawable.sym_password, go = true) { edit() }) {
                            detail = str(if (it.secrets.isEmpty) R.string.app_password_none else R.string.app_password_saved)
                        },
                        live(context.row(str(R.string.app_on_vpn), icon = R.drawable.sym_vpn_lock, go = true) { edit() }) { now ->
                            val vpn = now.fields.ssh?.vpn
                            detail = when {
                                vpn == null -> str(R.string.app_on_vpn_same)
                                vpn.entry != null -> str(R.string.app_on_vpn_through, vpn.entry)
                                else -> vpn.command
                            }
                        },
                        live(context.row(str(R.string.ssh_run), icon = R.drawable.sym_play_arrow, go = true) { edit() }) { detail = it.fields.ssh?.run ?: str(R.string.app_nothing) },
                    ),
                )
            }
            t.builtin == null -> {
                scroll.add(context.label(str(if (t.entry.source == LauncherEntry.Source.SHORTCUT) R.string.app_this_command else R.string.app_this_program)))
                scroll.add(
                    context.group(
                        live(context.row(str(R.string.editor_field_exec), icon = R.drawable.sym_code) { command() }) { detail = it.entry.exec },
                        live(context.switchRow(str(R.string.editor_field_terminal), icon = R.drawable.sym_terminal) { on -> edit { f, e -> TileEdit.terminal(e, f, on) } }) { checked = it.entry.terminal },
                        live(context.row(str(R.string.editor_field_env), icon = R.drawable.sym_tune) { env() }) {
                            detail = it.fields.env?.keys?.joinToString(", ")?.ifEmpty { null } ?: str(R.string.app_nothing)
                        },
                        live(context.switchRow(str(R.string.app_links), str(R.string.app_links_detail), R.drawable.sym_open_in_new) { on ->
                            if (on) actions.setBrowser(distro, t.entry) else actions.unsetBrowser()
                        }) { checked = DefaultBrowser.current == DefaultBrowser.Ref(distro, route.b) }.takeIf { t.entry.browser },
                    ),
                )
            }
        }
    }

    private fun site(t: Tile): RowGroup {
        // Syncthing's address isn't the user's to set.
        val own = t.builtin == null
        return context.group(
            live(context.row(str(R.string.web_address), icon = R.drawable.sym_globe) { address(vpn = false) }) { detail = it.web.url }.takeIf { own },
            live(context.row(str(R.string.web_vpn_address), icon = R.drawable.sym_vpn_lock) { address(vpn = true) }) { detail = it.web.vpnUrl ?: str(R.string.app_same_address) }.takeIf { own },
            live(context.row(str(R.string.app_opens_in), icon = R.drawable.sym_deployed_code) { browser() }) {
                val name = it.browser?.name ?: str(R.string.app_nothing)
                detail = if (it.web.browser == null && it.browser != null) str(R.string.web_browser_auto, name) else name
            },
            live(context.switchRow(str(R.string.web_kiosk), str(R.string.web_kiosk_detail), R.drawable.sym_fullscreen) { on -> web { it.copy(kiosk = on) } }) { checked = it.web.kiosk },
            // Only Firefox and Zen can load a page again by themselves. The choice is kept for them.
            live(context.switchRow(str(R.string.web_reload), str(R.string.web_reload_detail), R.drawable.sym_restart_alt) { on -> web { it.copy(reload = on) } }) { checked = it.web.reload }
                .takeIf { t.browserReloads },
        )
    }

    /** What the pages about how it runs don't have: they are the same for every level. */
    private fun terminal(t: Tile) {
        val ends = t.fields.ssh != null || t.builtin != null
        scroll.add(context.label(str(R.string.app_this_terminal)))
        scroll.add(
            context.group(
                live(context.row(str(R.string.term_keys_bar), icon = R.drawable.sym_keyboard) {
                    threeWay(R.string.term_keys_bar, R.string.term_shown, R.string.term_hidden, { it.term?.keysBar }, { it.keysBar }) { f, on -> TileEdit.term(f) { it.copy(keysBar = on) } }
                }) { now -> say(this, now, now.fields.term?.keysBar, { it.keysBar }, R.string.term_shown, R.string.term_hidden) },
                live(context.row(str(R.string.term_at_end), icon = R.drawable.sym_logout) {
                    threeWay(R.string.term_at_end, R.string.term_stays, R.string.term_closes, { it.term?.keepOpen }, { it.keepOpen }) { f, on -> TileEdit.term(f) { it.copy(keepOpen = on) } }
                }) { now -> say(this, now, now.fields.term?.keepOpen, { it.keepOpen }, R.string.term_stays, R.string.term_closes) }.takeIf { ends },
            ),
        )
    }

    private fun say(row: Row, t: Tile, chosen: Boolean?, of: (TerminalLook) -> Boolean, yes: Int, no: Int) {
        row.value = str(if (chosen ?: of(t.above ?: TerminalLook())) yes else no)
        row.own = chosen != null && t.above != null
        row.detail = if (t.above == null) null else if (chosen != null) str(R.string.run_set_here) else str(R.string.run_same_as, str(R.string.builtin_term))
    }

    private fun threeWay(title: Int, yes: Int, no: Int, chosen: (EntryFields) -> Boolean?, of: (TerminalLook) -> Boolean, set: (EntryFields, Boolean?) -> EntryFields) {
        val t = tile ?: return
        val above = t.above
        val now = chosen(t.fields)
        val choices: List<Boolean?>
        val names: List<Pair<CharSequence, CharSequence?>>
        if (above == null) {
            choices = listOf(true, false)
            names = listOf(str(yes) to null, str(no) to null)
        } else {
            choices = listOf(null, true, false)
            names = listOf(str(R.string.run_same_as, str(R.string.builtin_term)) to str(if (of(above)) yes else no), str(yes) to null, str(no) to null)
        }
        val on = choices.indexOf(if (above == null) now ?: of(TerminalLook()) else now)
        context.pick(str(title), t.name, names, on) { i ->
            // The default is no choice: it follows a new one.
            val value = if (above == null && choices[i] == of(TerminalLook())) null else choices[i]
            edit { f, _ -> set(f, value) }
        }
    }

    private fun safety(t: Tile) {
        scroll.add(context.label(str(R.string.distro_safety)))
        val terminal = t.builtin == LauncherEntry.Builtin.TERM
        lateinit var lock: Row
        lock = live(context.switchRow(str(R.string.distro_lock), icon = R.drawable.sym_lock) { on ->
            if (!on) return@switchRow edit { f, _ -> TileEdit.lock(f, on = false, again = false) }
            DistroLock.prepare(activity) { ok ->
                if (!ok) {
                    lock.checked = false
                    return@prepare
                }
                // Whoever locks it may still open it now.
                unlocked = true
                change(done = { DistroLock.grantTile(distro, id) }) { f, _ -> TileEdit.lock(f, on = true, again = f.lockAgain == true) }
            }
        }) {
            checked = it.fields.locked == true
            detail = str(if (terminal) R.string.app_lock_terminal else R.string.app_lock_detail)
        }
        val again = live(context.switchRow(str(R.string.lock_again), str(R.string.lock_again_detail), R.drawable.sym_fingerprint) { on -> edit { f, _ -> TileEdit.lock(f, on = true, again = on) } }) {
            checked = it.fields.lockAgain == true
        }.takeIf { t.fields.locked == true }
        // Its own database, and what it asked for through the desktop portal (notes/shortcuts.md).
        val keepass = if (!t.isSite && KeePassXc.runs(t.entry.exec)) {
            context.row(str(KeePassActivity.titleFor(context, distro)), str(R.string.app_keepass_detail), R.drawable.sym_key, go = true) { activity.startActivity(KeePassActivity.intent(activity, distro)) }
        } else {
            null
        }
        val keys = t.keys?.let { program ->
            context.row(str(R.string.shortcut_edit), str(R.string.app_keys_detail), R.drawable.sym_bolt, go = true) {
                activity.startActivity(ProgramKeysActivity.edit(activity, distro, program, t.name))
            }
        }
        val location = if (t.location == null) null else {
            live(context.switchRow(str(R.string.location_allowed), str(R.string.location_allowed_detail), R.drawable.sym_location_on) { on -> allowLocation(t, on) }) {
                checked = it.location == true
            }
        }
        scroll.add(context.group(lock, again, keepass, keys, location))
    }

    private fun allowLocation(t: Tile, on: Boolean) {
        val program = GlobalShortcuts.programOf(t.entry.exec) ?: return
        val app = activity.applicationContext
        scope.launch {
            withContext(Dispatchers.IO) { KeysStore.of(app, distro).update(program) { it.copy(location = on) } }
            if (!on) PhoneLocation.takenBack(distro, program)
            load()
        }
    }

    private fun onApps() {
        scroll.add(context.label(str(R.string.app_on_apps)))
        scroll.add(
            context.group(
                live(context.row(str(R.string.app_group), icon = R.drawable.sym_grid_view) { tile?.let { actions.move(distro, it.entry) } }) { now ->
                    value = now.groups.first { it.id == TileGroup.of(now.entry, now.groups) }.title(context)
                },
                live(context.switchRow(str(R.string.app_hidden), str(R.string.app_hidden_detail), R.drawable.sym_visibility_off) { on -> tile?.let { actions.hide(distro, it.entry, on) } }) { checked = it.entry.hidden || it.fields.hidden == true },
            ),
        )
    }

    private fun remove(t: Tile) {
        val shortcut = t.entry.source == LauncherEntry.Source.SHORTCUT
        val row = context.row(str(R.string.launcher_action_uninstall), icon = R.drawable.sym_delete, danger = true) {
            uninstallCommand?.let { command -> tile?.let { actions.uninstall(distro, it.entry, command) } }
        }.apply { visibility = View.GONE }
        uninstall = row
        val reset = !shortcut && t.entry.overridden.isNotEmpty()
        val label = context.label(str(R.string.app_remove))
        if (!shortcut && !reset) label.visibility = View.GONE
        scroll.add(label)
        scroll.add(
            context.group(
                context.row(str(R.string.app_reset), str(R.string.app_reset_detail), R.drawable.sym_undo) { reset() }.takeIf { reset },
                context.row(str(R.string.app_delete, t.name), icon = R.drawable.sym_delete, danger = true) {
                    tile?.let { actions.confirmDelete(distro, it.entry) { host.drop(route) } }
                }.takeIf { shortcut },
                row.takeIf { !shortcut },
            ),
        )
        if (!shortcut) scope.launch {
            uninstallCommand = withContext(Dispatchers.IO) { actions.uninstallOf(distro, t.entry) }
            uninstall?.visibility = if (uninstallCommand == null) View.GONE else View.VISIBLE
            if (uninstallCommand != null) label.visibility = View.VISIBLE
        }
    }

    // ---- changes ------------------------------------------------------------

    private fun edit(to: (EntryFields, LauncherEntry) -> EntryFields) {
        val entry = tile?.entry ?: return
        change { f, _ -> to(f, entry) }
    }

    /** [to] gets the store's record and the file name of [icon]; null from it: there is nothing to change. Survives the page. */
    private fun change(icon: Pair<ByteArray, String>? = null, done: () -> Unit = {}, to: (EntryFields, String?) -> EntryFields?) {
        val shortcut = tile?.entry?.source == LauncherEntry.Source.SHORTCUT
        saving.launch {
            val result = withContext(writes) {
                runCatching {
                    store.update(distro, icon) { s, file ->
                        // Deleted meanwhile, maybe on another device.
                        if (shortcut && id !in s.shortcuts) return@update null
                        val next = to(s.fields(id) ?: EntryFields(), file) ?: return@update null
                        if (shortcut) s.withShortcut(id, next) else s.withOverride(id, next)
                    }
                }
            }
            if (result.getOrNull() == null) {
                Toast.makeText(context, result.exceptionOrNull()?.let { str(R.string.editor_save_failed, it.message) } ?: str(R.string.editor_delete_failed), Toast.LENGTH_LONG).show()
            } else {
                done()
            }
            AppLists.refresh(distro)
            // Also puts a switch back that couldn't be saved.
            if (!activity.isDestroyed) load()
        }
    }

    private fun command() {
        val t = tile ?: return
        val own = t.entry.source == LauncherEntry.Source.SHORTCUT
        context.type(
            str(R.string.editor_field_exec), if (own) null else str(R.string.app_command_reset), t.entry.exec, t.entry.packagedValue("exec"),
            check = { if (own && it.isBlank()) str(R.string.app_command_missing) else null },
        ) { typed -> edit { f, e -> TileEdit.command(e, f, typed) } }
    }

    private fun web(change: (WebApp) -> WebApp) = web(change) {}

    private fun web(change: (WebApp) -> WebApp, done: (LauncherEntry) -> Unit) {
        val t = tile ?: return
        val app = context.applicationContext
        change(done = {
            saving.launch(Dispatchers.IO) {
                runCatching {
                    WebApps.refreshPin(app, t.inst, id)
                    if (t.builtin == null) LauncherEntry.find(app, t.inst, id)?.let(done)
                }
            }
        }) { f, _ ->
            val web = change(f.web ?: WebApp.OWN)
            val browser = WebApps.browserFor(store.rootfs(distro), t.browsers, distro, web.browser)
            TileEdit.web(t.entry, f, web, WebApp.plainCommand(browser?.exec, browser?.let { WebApp.kindOf(store.rootfs(distro), it.exec) }, web.url))
        }
    }

    private fun address(vpn: Boolean) {
        val t = tile ?: return
        val app = context.applicationContext
        context.type(
            str(if (vpn) R.string.web_vpn_address else R.string.web_address), if (vpn) str(R.string.web_vpn_detail) else null,
            (if (vpn) t.web.vpnUrl else t.web.url).orEmpty(), str(if (vpn) R.string.web_vpn_hint else R.string.web_address_hint),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            check = { if (vpn && it.isBlank() || WebApp.normalize(it) != null) null else str(R.string.web_address_invalid) },
        ) { typed ->
            val address = WebApp.normalize(typed)
            // Its icon came with the old address.
            web({ if (vpn) it.copy(vpnUrl = address) else it.copy(url = address ?: it.url) }) { e -> WebApps.fetchMissingIcon(app, t.inst, e, replace = e.web?.siteIcon == true) }
        }
    }

    private fun browser() {
        val t = tile ?: return
        val picked = t.web.browser
        val auto = WebApps.browserFor(store.rootfs(distro), t.browsers, distro, null)
            ?: return Toast.makeText(context, R.string.web_no_browser, Toast.LENGTH_LONG).show()
        val ids = (listOf(null) + t.browsers.map { it.id } + picked).distinct()
        val names = ids.map { b -> if (b == null) str(R.string.web_browser_auto, auto.name) to str(R.string.web_browser_auto_detail) else (t.browsers.firstOrNull { it.id == b }?.name ?: b) to null }
        context.pick(str(R.string.app_opens_in), t.name, names, ids.indexOf(picked)) { i -> web { it.copy(browser = ids[i]) } }
    }

    private fun env() {
        val t = tile ?: return
        EnvSheet(context, t.fields.env.orEmpty().toList(), t.name) { rows -> edit { f, _ -> TileEdit.env(f, rows) } }
    }

    private fun reset() {
        val t = tile ?: return
        context.ask(str(R.string.app_reset), str(R.string.editor_reset_confirm, t.name), str(R.string.editor_reset), danger = true) {
            edit { f, _ -> f.reset() }
        }
    }

    /** Name and icon, which are saved together. */
    private inner class IconSheet(private val t: Tile) {
        private val sheet = Sheet(context, str(R.string.app_look_title), t.name)
        private val picture = AppIcon(context, AppIcons.LARGE).show(t.entry)
        private val name = context.input(
            t.fields.name ?: t.entry.name, if (t.entry.source == LauncherEntry.Source.SHORTCUT) TileEdit.usualName(t.fields) else t.entry.packagedValue("name"),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        )
        private val status = context.note("").apply { visibility = View.GONE }

        /** What Save stores: an image, a name of the distro's icons ("" for the one it came with), or null for no change. */
        private var image: IconImport.Result? = null
        private var named: String? = null
        private var fromSite = false
        private var working: Job? = null

        fun show() {
            look = this
            sheet.onClosed = {
                if (look === this) look = null
                working?.cancel()
            }
            val buttons = FlowRow(context, 8, 8)
            buttons.set(
                listOfNotNull(
                    context.button(str(R.string.app_icon_distro), small = true) {
                        pickIcon.launch(Intent(activity, IconPickerActivity::class.java).putExtra(IconPickerActivity.EXTRA_ID, distro))
                    },
                    context.button(str(R.string.app_icon_file), small = true) { loadIcon.launch(arrayOf("image/*")) },
                    context.button(str(R.string.web_icon_get), small = true) { site() }.takeIf { t.isSite && t.builtin == null },
                    context.button(str(R.string.app_icon_original), small = true) { named("") }.takeIf { t.entry.icon.isNotEmpty() || t.entry.iconFile.isNotEmpty() },
                ),
            )
            sheet.add(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(picture)
                addView(buttons, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(16) })
            }, 10)
            sheet.add(status, 6).add(context.label(str(R.string.editor_field_name))).add(name)
            sheet.add(context.button(str(R.string.action_save), ButtonKind.MAIN) { save() }, 18)
            sheet.show()
        }

        private fun say(text: Int?) {
            status.text = text?.let { str(it) }
            status.visibility = if (text == null) View.GONE else View.VISIBLE
        }

        /** One of the distro's icons, or with "" the one it came with. */
        fun named(icon: String) {
            working?.cancel()
            say(null)
            named = icon
            image = null
            working = scope.launch {
                val wanted = icon.ifEmpty { t.entry.packagedValue("icon").takeIf { t.entry.source != LauncherEntry.Source.SHORTCUT }.orEmpty() }
                val path = if (wanted.isEmpty()) "" else withContext(Dispatchers.IO) {
                    runCatching { NativeBridge.nativeResolveIcon(store.rootfs(distro).absolutePath, wanted) }.getOrDefault("")
                }
                picture.show(path, t.entry.terminal, t.builtin)
            }
        }

        fun imported(uri: Uri) = take(fromSite = false) {
            runCatching { IconImport.import(context, uri, File(context.cacheDir, "icon-import")) }
                .onFailure { withContext(Dispatchers.Main) { Toast.makeText(context, str(R.string.editor_icon_import_failed, it.message), Toast.LENGTH_LONG).show() } }
                .getOrNull()
        }

        private fun site() {
            say(R.string.web_icon_searching)
            take(fromSite = true) {
                val found = runCatching { WebApps.look(context.applicationContext, distro, t.web) }.getOrNull()
                val icon = found?.icon
                withContext(Dispatchers.Main) { say(if (found == null) R.string.web_icon_unreachable else if (icon == null) R.string.web_icon_none else null) }
                icon?.let { IconImport.Result(it, WebApps.iconSlug(t.web)) }
            }
        }

        private fun take(fromSite: Boolean, get: suspend () -> IconImport.Result?) {
            working?.cancel()
            working = scope.launch {
                val file = File(context.cacheDir, "icon-preview-${System.nanoTime()}.png")
                val got = withContext(Dispatchers.IO) {
                    context.cacheDir.listFiles { f -> f.name.startsWith("icon-preview-") }?.forEach { it.delete() }
                    get()?.also { file.writeBytes(it.bytes) }
                } ?: return@launch
                image = got
                named = null
                this@IconSheet.fromSite = fromSite
                picture.show(file.path, t.entry.terminal)
            }
        }

        private fun save() {
            val typed = name.text.toString()
            val image = image
            val named = named
            val fromSite = fromSite
            val app = context.applicationContext
            change(image?.let { it.bytes to it.slug }, done = {
                if (t.isSite || t.fields.ssh != null) saving.launch(Dispatchers.IO) { runCatching { WebApps.refreshPin(app, t.inst, id) } }
            }) { f, file ->
                val next = TileEdit.name(t.entry, f, typed)
                if (file != null) TileEdit.image(next, file, fromSite) else if (named != null) TileEdit.icon(t.entry, next, named) else next
            }
            sheet.close()
        }
    }
}

/** Variables a program starts with. */
private class EnvSheet(private val context: Context, env: List<Pair<String, String>>, name: String, private val save: (List<Pair<String, String>>) -> Unit) {
    private val sheet = Sheet(context, context.getString(R.string.editor_field_env), name)
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val rows = ArrayList<Pair<EditText, EditText>>()

    init {
        env.forEach { (k, v) -> add(k, v) }
        if (env.isEmpty()) add("", "")
        sheet.add(list, 8)
        sheet.add(context.button(context.getString(R.string.app_env_add), ButtonKind.TEXT, R.drawable.sym_add) { add("", "").requestFocus() }, 4)
        sheet.add(context.button(context.getString(R.string.action_save), ButtonKind.MAIN) { done() }, 10)
        sheet.show()
    }

    private fun add(name: String, value: String): EditText {
        val key = context.input(name, context.getString(R.string.editor_env_name_hint))
        val text = context.input(value, context.getString(R.string.editor_env_value_hint))
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(key, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.2f).also { it.marginStart = context.dp(6) })
        val pair = key to text
        row.addView(context.iconButton(R.drawable.sym_close, context.getString(R.string.editor_env_remove)) {
            list.removeView(row)
            rows.remove(pair)
        })
        rows += pair
        list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = context.dp(6) })
        return key
    }

    private fun done() {
        val typed = TileEdit.envRows(rows.map { (k, v) -> k.text.toString() to v.text.toString() })
        val bad = TileEdit.badEnvNames(typed)
        for ((k, _) in rows) {
            val name = k.text.toString().trim()
            k.error = if (name !in bad) null else context.getString(if (DesktopEntryFile.isValidEnvName(name)) R.string.editor_env_duplicate else R.string.editor_env_invalid)
        }
        if (bad.isNotEmpty()) return
        save(typed)
        sheet.close()
    }
}

/** What has to be typed for a new website, SSH connection or own command, and for changing a connection. */
class TileFormPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    /** Empty: a new one. */
    private val id = route.b
    private val kind = runCatching { NewTile.valueOf(route.c) }.getOrDefault(NewTile.WEBSITE)
    private val store = LauncherStore(host.activity)
    private lateinit var scroll: PageColumn
    private lateinit var save: View

    /** Null while there is nothing to save yet. */
    private var ready: () -> Boolean = { false }
    private var dirty: () -> Boolean = { false }
    private var write: (LauncherEntries, String) -> LauncherEntries = { s, _ -> s }
    private var newName: () -> String = { "" }
    private var written: (Context, Installation, String) -> Unit = { _, _, _ -> }
    private var secrets: () -> SshSecrets = { SshSecrets() }

    /** One of the user's own groups, for a new tile. */
    private var group: String? = null

    override fun create(): View {
        scroll = column()
        val inst = InstallationStore(context).load(distro)
        scroll.add(
            topBar(
                str(when (kind) {
                    NewTile.WEBSITE -> R.string.app_new_website
                    NewTile.SSH -> if (id.isEmpty()) R.string.ssh_title_new else R.string.app_this_connection
                    NewTile.COMMAND -> R.string.app_new_command
                }),
                inst?.let { DistroRegistry.displayLabel(it) },
            ),
        )
        save = context.button(str(if (id.isEmpty()) R.string.app_add else R.string.action_save), ButtonKind.MAIN) { save() }
        if (inst == null || !DistroLock.allows(context, inst)) {
            scroll.post { host.drop(route) }
            return scroll
        }
        when (kind) {
            NewTile.WEBSITE -> website(inst)
            NewTile.SSH -> connection()
            NewTile.COMMAND -> command()
        }
        return scroll
    }

    private fun finish(groupKind: () -> TileGroup.Kind) {
        if (id.isEmpty()) scope.launch {
            val groups = withContext(Dispatchers.IO) { store.load(distro) }?.allGroups.orEmpty()
            // Without one of their own there is nothing to choose.
            if (groups.none { it.own }) return@launch
            lateinit var row: Row
            fun name() = groups.first { if (group == null) it.kind == groupKind() else it.id == group }.title(context)
            row = context.row(str(R.string.app_group), icon = R.drawable.sym_grid_view, value = name()) {
                context.pickGroup(null, groups, groupKind(), group, null) {
                    group = it
                    row.value = name()
                }
            }
            kindChanged = { row.value = name() }
            val at = scroll.column.indexOfChild(save)
            scroll.column.addView(context.group(row), at, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(20) })
        }
        scroll.add(save, 20)
        check()
    }

    /** What it would be without a group of its own. */
    private var kindChanged: () -> Unit = {}

    private fun check() {
        save.isEnabled = ready()
    }

    override fun onBack(): Boolean {
        if (!dirty()) return false
        context.ask(str(R.string.editor_discard_confirm), null, str(R.string.editor_discard), danger = true, no = str(R.string.editor_keep_editing)) {
            dirty = { false }
            host.back()
        }
        return true
    }

    private fun field(title: Int, hint: CharSequence?, type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, detail: Int = 0): EditText {
        scroll.add(context.label(str(title)))
        val edit = context.input("", hint, type)
        edit.doAfterTextChanged { check() }
        scroll.add(edit)
        if (detail != 0) scroll.add(context.note(str(detail)).apply { setPadding(dp(6), dp(6), dp(6), 0) })
        return edit
    }

    private fun website(inst: Installation) {
        val url = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        val address = field(R.string.web_address, str(R.string.web_address_hint), url)
        val name = field(R.string.editor_field_name, str(R.string.app_name_of_site), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        address.doAfterTextChanged { name.hint = WebApp.normalize(it.toString())?.let(WebApp::nameFor) ?: str(R.string.app_name_of_site) }
        val vpn = field(R.string.web_vpn_address, str(R.string.web_vpn_hint), url, R.string.web_vpn_detail)
        var kiosk = true
        scroll.add(context.label(""))
        scroll.add(context.group(context.switchRow(str(R.string.web_kiosk), str(R.string.web_kiosk_detail), R.drawable.sym_fullscreen, true) { kiosk = it }))
        val none = context.note(str(R.string.web_no_browser), context.look.warn).apply { visibility = View.GONE }
        scroll.add(none, 10)
        var browser: LauncherEntry? = null
        scope.launch {
            browser = withContext(Dispatchers.IO) { runCatching { WebApps.browserFor(context, inst, null) }.getOrNull() }
            none.visibility = if (browser == null) View.VISIBLE else View.GONE
        }
        fun web(): WebApp? {
            val whole = WebApp.normalize(address.text.toString()) ?: return null
            val other = vpn.text.toString().trim()
            return WebApp.NEW.copy(url = whole, vpnUrl = if (other.isEmpty()) null else WebApp.normalize(other) ?: return null, kiosk = kiosk)
        }
        ready = { web() != null }
        dirty = { listOf(address, name, vpn).any { it.text.isNotBlank() } }
        newName = { name.text.toString().trim().ifEmpty { web()?.let { WebApp.nameFor(it.url) }.orEmpty() } }
        write = { s, new ->
            val web = web()!!
            val plain = WebApp.plainCommand(browser?.exec, browser?.let { WebApp.kindOf(store.rootfs(distro), it.exec) }, web.url)
            s.withShortcut(new, EntryFields(name = newName(), exec = plain, terminal = false, web = web))
        }
        written = { app, on, new -> LauncherEntry.find(app, on, new)?.let { WebApps.fetchMissingIcon(app, on, it) } }
        finish { TileGroup.Kind.WEBSITES }
        address.requestFocus()
    }

    private fun command() {
        val exec = field(R.string.editor_field_exec, str(R.string.app_command_hint), detail = R.string.app_command_detail)
        val name = field(R.string.editor_field_name, null, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        exec.doAfterTextChanged { name.hint = it.toString().trim() }
        // Mostly programs of the terminal: others come with a tile of their own.
        var terminal = true
        scroll.add(context.label(""))
        scroll.add(context.group(context.switchRow(str(R.string.editor_field_terminal), str(R.string.app_terminal_detail), R.drawable.sym_terminal, true) {
            terminal = it
            kindChanged()
        }))
        ready = { exec.text.isNotBlank() }
        dirty = { exec.text.isNotBlank() || name.text.isNotBlank() }
        newName = { name.text.toString().trim().ifEmpty { exec.text.toString().trim() } }
        write = { s, new -> s.withShortcut(new, EntryFields(name = name.text.toString().trim().ifEmpty { null }, exec = exec.text.toString().trim(), terminal = terminal)) }
        finish { if (terminal) TileGroup.Kind.TERMINALS else TileGroup.Kind.PROGRAMS }
        exec.requestFocus()
    }

    private fun connection() {
        scope.launch {
            val kept = withContext(Dispatchers.IO) { store.load(distro) } ?: return@launch host.drop(route)
            val passwords by lazy { store.passwords(distro) }
            val old = kept.shortcuts[id]
            if (id.isNotEmpty() && old?.ssh == null) return@launch host.drop(route)
            val had = if (id.isEmpty()) SshSecrets() else withContext(Dispatchers.IO) { passwords.get(id) }
            val last = withContext(Dispatchers.IO) { kept.lastEntryMachine { passwords.get(it) } }
            val fields = SshFields(context, old?.ssh, had, last?.login, { use ->
                // Its password belongs to a tile that may be locked.
                val locked = last?.lockedAs
                if (locked == null) use() else DistroLock.authenticate(activity, str(R.string.lock_prompt_title, locked)) { if (it) use() }
            }) { check() }
            scroll.add(fields.view, 4)
            val name = if (id.isEmpty()) field(R.string.editor_field_name, null, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) else null
            val before = fields.tile to fields.secrets
            ready = {
                name?.hint = fields.tile.defaultName
                fields.tile.isComplete
            }
            dirty = { (fields.tile to fields.secrets) != before || !name?.text.isNullOrBlank() }
            newName = { name?.text?.toString()?.trim().orEmpty().ifEmpty { fields.tile.defaultName } }
            secrets = { fields.secrets }
            write = { s, new ->
                val tile = fields.tile
                val base = s.shortcuts[new] ?: EntryFields(name = newName())
                s.withShortcut(new, TileEdit.ssh(base, tile)).let { if (tile.hasEntry) it.copy(lastEntry = new) else it }
            }
            written = { app, on, new -> WebApps.refreshPin(app, on, new) }
            finish { TileGroup.Kind.TERMINALS }
        }
    }

    private fun save() {
        if (!ready()) return
        save.isEnabled = false
        val app = context.applicationContext
        val typed = secrets()
        val wanted = newName()
        val into = group
        saving.launch {
            var saved: String? = null
            val result = withContext(writes) {
                runCatching {
                    store.update(distro) { s, _ ->
                        if (id.isNotEmpty() && id !in s.shortcuts) return@update null
                        val at = id.ifEmpty { s.newShortcutId(wanted) }.also { saved = it }
                        write(s, at).let { if (into == null) it else it.inGroup(listOf(at), into) }
                    }
                }
            }
            val new = saved
            if (result.getOrNull() == null || new == null) {
                save.isEnabled = true
                val why = result.exceptionOrNull()?.let { app.getString(R.string.editor_save_failed, it.message) } ?: app.getString(R.string.editor_delete_failed)
                return@launch Toast.makeText(app, why, Toast.LENGTH_LONG).show()
            }
            withContext(writes) {
                if (kind == NewTile.SSH) {
                    val ok = runCatching { store.passwords(distro).set(new, typed) }.onFailure { Log.w(TAG, "ssh: saving passwords failed: $it") }.isSuccess
                    SyncEngine.kick()
                    if (!ok) withContext(Dispatchers.Main) { Toast.makeText(app, R.string.ssh_password_not_saved, Toast.LENGTH_LONG).show() }
                }
                runCatching { InstallationStore(app).load(distro)?.let { written(app, it, new) } }
            }
            AppLists.refresh(distro)
            dirty = { false }
            if (activity.isDestroyed) return@launch
            val ask = !typed.isEmpty && withContext(Dispatchers.IO) { SyncEngine.needsPassphrase(distro) }
            if (ask) PassphraseDialog.show(activity) { done(new) } else done(new)
        }
    }

    private fun done(new: String) {
        if (id.isNotEmpty()) return host.back()
        // Its page takes the place of this one.
        host.drop(route)
        host.open(Route.app(distro, new), null)
    }
}
