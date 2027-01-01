package me.phie.tawc.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.AndoBrokers
import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.Folders
import me.phie.tawc.install.BindShadow
import me.phie.tawc.install.DistroColor
import me.phie.tawc.install.Distros
import me.phie.tawc.install.ExportActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationService
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.ManageBindsActivity
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.CHINA_MIRROR_REGION_ID
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.distro.hasCjkFont
import me.phie.tawc.install.applyMirrorRegion
import me.phie.tawc.install.showCjkFontHint
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.Levels
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.session.SessionService
import me.phie.tawc.session.SessionWake
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.DoorDrawable
import me.phie.tawc.ui.DoorSize
import me.phie.tawc.ui.FlowRow
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.QuickButton
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.door
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.group
import me.phie.tawc.ui.heading
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pick
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.quickRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.ui.symbolView
import me.phie.tawc.ui.tones
import me.phie.tawc.zerotier.ZeroTier
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** One thread for all writes, so taps count in their order. */
internal val writes: ExecutorCoroutineDispatcher =
    Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-pages").apply { isDaemon = true } }.asCoroutineDispatcher()

/** What a distro is, in words: its system, or what an import says it is. */
internal fun Context.systemOf(inst: Installation): String = DistroRegistry.forInstallation(inst)?.displayName
    ?: if (inst.state == Installation.State.CORRUPT) inst.distro else getString(R.string.distro_info_unsupported, inst.osName ?: inst.distro)

internal fun isTerminalReady(inst: Installation): Boolean = inst.state == Installation.State.READY && inst.method == TawcrootMethod.KEY

/** What is going on with an install that can't be used now, or null. */
internal fun Context.stateOf(inst: Installation): String? = when (inst.state) {
    Installation.State.READY -> null
    Installation.State.INSTALLING -> getString(R.string.install_state_installing)
    Installation.State.UNINSTALLING -> getString(R.string.install_state_uninstalling)
    Installation.State.FAILED -> getString(R.string.install_state_failed)
    Installation.State.CORRUPT -> getString(R.string.install_state_corrupt)
}?.replaceFirstChar { it.titlecase() }

/** The operation that works on [inst] now, or null. */
internal fun operationOf(inst: Installation): String? = when (inst.state) {
    Installation.State.INSTALLING -> if (OperationsRegistry.get("import:${inst.id}") != null) "import:${inst.id}" else "install:${inst.id}"
    Installation.State.UNINSTALLING -> "uninstall:${inst.id}"
    else -> null
}

/** All distros, and how to get another one. */
class DistrosPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var scroll: PageColumn
    private val cards by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }

    override fun create(): View {
        scroll = if (host.wide) PageColumn(context, 12, 12) else column()
        scroll.add(context.heading(str(R.string.place_distros)))
        scroll.add(context.subtitle(str(R.string.distros_sub)))
        scroll.add(cards)
        scroll.add(
            context.group(
                context.row(str(R.string.distros_add), str(R.string.distros_add_detail), R.drawable.sym_add) { open(Route(Route.Kind.SETUP)) },
                context.row(str(R.string.distros_import), str(R.string.distros_import_detail), R.drawable.sym_upload) {
                    activity.startActivity(Intent(activity, me.phie.tawc.install.ImportActivity::class.java))
                },
            ),
            8,
        )
        follow(Distros.all) { render() }
        follow(DistroFacts.changes()) { render() }
        return scroll
    }

    override fun onShow() = render()

    override fun onBeside() = render()

    private fun render() {
        val beside = host.shownBeside(Place.DISTROS)
        cards.removeAllViews()
        for (inst in Distros.now(context)) {
            val on = host.wide && beside?.a == inst.id
            val tones = context.tones(inst)
            cards.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = context.pressable(if (on) tones.soft else look.card, 26f, 26f, if (on) 0 else look.edge)
                foreground = context.focusRing(26f)
                isSelected = on
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(context.doorView(inst, DoorSize.M))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(context).apply {
                            text = DistroRegistry.displayLabel(inst)
                            look(19f, look.ink, 600)
                        })
                        addView(TextView(context).apply {
                            text = context.systemOf(inst)
                            look(14f, look.muted)
                        })
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(15) })
                    addView(context.symbolView(R.drawable.sym_chevron_right), LinearLayout.LayoutParams(dp(22), dp(22)))
                })
                val facts = context.stateOf(inst)?.let { listOf(DistroFacts.fact(context, it)) } ?: DistroFacts.views(context, inst)
                addView(FlowRow(context).set(facts), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(13) })
                setOnClickListener { open(Route.distro(inst.id)) }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = context.dp(10) })
        }
    }
}

/** One distro: what it does now, and everything that is only its own (notes/home.md). */
class DistroPage(host: PageHost, route: Route) : Page(host, route) {
    private val id = route.a
    private val store = InstallationStore(host.activity)
    private var inst: Installation? = null
    private lateinit var scroll: PageColumn
    private var built: Any? = null

    private var headText: TextView? = null
    private var headName: TextView? = null
    private var awake: QuickButton? = null
    private var exit: QuickButton? = null
    private var run: RunPageRows? = null
    private var networks: Row? = null
    private var sync: Row? = null
    private var remote: Row? = null
    private var folders: Row? = null
    private var remoteFolders: Row? = null
    private var mirror: Row? = null
    private var lock: Row? = null
    private var ando: Row? = null
    private var storage: Row? = null

    override fun create(): View {
        scroll = column()
        follow(Distros.all) { render() }
        follow(DistroFacts.changes()) { render() }
        follow(SessionWake.held) { render() }
        follow(RemoteSession.state) { render() }
        follow(OperationsRegistry.ops) { render() }
        follow(FolderStore.changed) { render() }
        follow(Folders.states) { render() }
        scope.launch {
            levelChanges().collectLatest { Levels.load(context, Level.Distro(id))?.let { run?.show(it) } }
        }
        return scroll
    }

    override fun onShow() = render()

    private fun render() {
        val now = Distros.now(context).firstOrNull { it.id == id }
        if (now == null) {
            if (Distros.all.value != null) scroll.post { host.drop(route) }
            return
        }
        inst = now
        // The colors are drawn into the views.
        val shape = listOf(now.state, now.method, DistroColor.of(now), DistroRegistry.displayLabel(now), now.failure)
        if (shape != built) {
            built = shape
            build(now)
        }
        show(now)
    }

    private fun build(inst: Installation) {
        scroll.column.removeAllViews()
        val name = DistroRegistry.displayLabel(inst)
        if (hasBack) scroll.add(topBar(""))
        scroll.add(head(inst), 6)
        val ready = inst.state == Installation.State.READY
        if (!ready) scroll.add(state(inst), 14)
        if (ready) {
            val terminal = isTerminalReady(inst)
            val distro = DistroRegistry.forInstallation(inst)
            awake = QuickButton(context, R.drawable.sym_coffee, str(R.string.distro_keep_awake), toggle = true) {
                SessionWake.set(id, id !in SessionWake.held.value)
            }
            exit = QuickButton(context, R.drawable.sym_logout, str(R.string.distro_exit)) { RunningPage.exit(activity, id) }
            scroll.add(
                context.quickRow(
                    QuickButton(context, R.drawable.sym_terminal, str(R.string.distro_terminal)) { terminal() }.takeIf { terminal },
                    QuickButton(context, R.drawable.sym_update, str(R.string.distro_update)) { update(activity, id) { open(Route(Route.Kind.LOG, it.toString())) } }
                        .takeIf { terminal && distro != null },
                    awake, exit,
                ),
            )
            scroll.add(context.label(str(R.string.distro_how)))
            run = RunPageRows(this, context, Level.Distro(id), ::open).also { scroll.add(it.group) }
            scope.launch { Levels.load(context, Level.Distro(id))?.let { run?.show(it) } }

            scroll.add(context.label(str(R.string.distro_connections)))
            networks = context.row(str(R.string.distro_networks), icon = R.drawable.sym_vpn_lock, go = true) { open(Route(Route.Kind.NETWORKS, id)) }
            sync = context.row(str(R.string.distro_sync), icon = R.drawable.sym_sync, go = true) { open(Route(Route.Kind.SYNC, id)) }
            remote = context.row(str(R.string.distro_remote), icon = R.drawable.sym_lan, go = true) { open(Route(Route.Kind.REMOTE, id)) }
            scroll.add(context.group(networks, sync.takeIf { terminal }, remote.takeIf { terminal }))

            val install = context.row(str(R.string.distro_install), str(R.string.distro_install_detail), R.drawable.sym_apps, go = true) {
                open(Route(Route.Kind.INSTALL_APPS, id))
            }.takeIf { terminal && distro?.appFamily != null }
            folders = if (terminal && me.phie.tawc.install.AllFilesAccess.declared(context)) {
                context.row(str(R.string.distro_folders), icon = R.drawable.sym_folder_shared, go = true) {
                    activity.startActivity(ManageBindsActivity.intentForInstall(activity, id))
                }
            } else {
                null
            }
            mirror = if (distro?.mirrorRegions?.isNotEmpty() == true) context.row(str(R.string.distro_mirror), icon = R.drawable.sym_cloud) { pickMirror() } else null
            remoteFolders = context.row(str(R.string.title_folders), icon = R.drawable.sym_dns, go = true) { open(Route(Route.Kind.FOLDERS, id)) }.takeIf { terminal }
            if (install != null || folders != null || mirror != null) {
                scroll.add(context.label(str(R.string.distro_files)))
                scroll.add(context.group(install, folders, remoteFolders, mirror))
            }

            scroll.add(context.label(str(R.string.distro_safety)))
            lock = context.switchRow(str(R.string.distro_lock), icon = R.drawable.sym_lock, onChange = ::lock)
            ando = context.switchRow(str(R.string.distro_ando), icon = R.drawable.sym_android, onChange = ::ando)
            scroll.add(context.group(lock, ando.takeIf { terminal }))
        } else {
            run = null
            awake = null
        }

        scroll.add(context.label(name))
        storage = context.row(str(R.string.distro_storage), str(R.string.distro_storage_detail), R.drawable.sym_storage, go = true) { open(Route(Route.Kind.STORAGE, id)) }
        scroll.add(
            context.group(
                context.row(str(R.string.distro_name_color), icon = R.drawable.sym_palette) { nameAndColor(activity, inst) }.takeIf { ready },
                storage,
                context.row(str(R.string.distro_export), icon = R.drawable.sym_upload) { DistroLock.runWhenUnlocked(activity, inst) { confirmExport(inst) } }
                    .takeIf { isTerminalReady(inst) },
                context.row(str(R.string.distro_delete, name), icon = R.drawable.sym_delete, danger = true) {
                    DistroLock.runWhenUnlocked(activity, inst) { confirmDelete(inst) }
                }.takeIf { operationOf(inst) == null },
            ),
        )
    }

    private fun head(inst: Installation): View = LinearLayout(context).apply {
        val tones = context.tones(inst)
        gravity = Gravity.CENTER_VERTICAL
        background = context.shape(tones.soft, 26f)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(context.doorView(inst, DoorSize.L))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = DistroRegistry.displayLabel(inst)
                look(24f, tones.ink, 700)
                letterSpacing = -0.01f
                androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
            }.also { headName = it })
            addView(TextView(context).apply { look(14.5f, tones.ink) }.also { headText = it })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(16) })
    }

    /** Why it can't be used. */
    private fun state(inst: Installation): View {
        val card = context.card(TextView(context).apply {
            text = context.stateOf(inst)
            look(17f, look.ink, 600)
        })
        inst.failure?.let { card.addView(context.note(it).apply { setTextIsSelectable(true) }) }
        operationOf(inst)?.let { op ->
            card.addView(
                context.button(str(R.string.apps_show_log), ButtonKind.MAIN, small = true) { activity.startActivity(LogScreenActivity.intentFor(activity, op)) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = context.dp(12) },
            )
        }
        return card
    }

    private fun show(inst: Installation) {
        val running = SessionService.running.value[id]
        val system = context.systemOf(inst)
        headText?.text = if (context.stateOf(inst) != null) system else if (running != null) str(R.string.distro_head_running, system, DistroFacts.since(running.since)) else str(R.string.distro_head_idle, system)
        if (inst.state != Installation.State.READY) return
        awake?.on = id in SessionWake.held.value
        awake?.isEnabled = running != null
        exit?.isEnabled = running != null || me.phie.tawc.syncthing.Syncthing.isRunning(id)
        val nets = ZeroTier.networksFor(id)
        networks?.detail = when {
            nets.isEmpty() -> str(R.string.distro_networks_none)
            nets.any { it.routeAll } -> str(R.string.distro_networks_all, nets.first { it.routeAll }.label)
            else -> nets.joinToString(", ") { it.label }
        }
        val status = SyncEngine.status.value[id]
        sync?.detail = when {
            status == null -> str(R.string.distro_sync_off)
            DistroFacts.sync(context, id) != str(R.string.distro_synced) -> DistroFacts.sync(context, id)
            status.devices.isEmpty() -> str(R.string.distro_sync_on)
            else -> context.resources.getQuantityString(R.plurals.distro_sync_with, status.devices.size, status.devices.size)
        }
        val access = RemoteSession.state.value
        remote?.detail = if (access.running && access.distroId == id) str(R.string.set_on) else str(R.string.distro_remote_off)
        folders?.detail = inst.externalBinds.size.let { n ->
            if (n == 0) str(R.string.distro_networks_none) else context.resources.getQuantityString(R.plurals.distro_folders_count, n, n, DistroRegistry.displayLabel(inst))
        }
        remoteFolders?.detail = FoldersPage.summary(context, inst)
        mirror?.detail = DistroRegistry.forInstallation(inst)?.resolveMirrorRegion(inst.mirrorRegion)?.label ?: str(R.string.settings_mirror_region_default)
        lock?.checked = inst.locked
        lock?.detail = str(if (DistroLock.hasScreenLock(context)) R.string.distro_lock_screen else R.string.distro_lock_password)
        val blocked = ZeroTier.andoBlockedBy(id)
        ando?.checked = inst.andoEnabled && blocked == null
        ando?.isEnabled = blocked == null
        ando?.detail = if (blocked != null) str(R.string.zt_ando_blocked, blocked.label) else str(R.string.distro_ando_detail)
    }

    // ---- what the rows do ---------------------------------------------------

    private fun terminal() {
        val inst = inst ?: return
        scope.launch {
            val entry = withContext(Dispatchers.IO) { LauncherEntry.builtinIn(context, inst, LauncherEntry.Builtin.TERM) }
            EntryLauncher.launch(context.applicationContext, inst, entry)
        }
    }

    /** Writes a change of the distro; [failed] puts the row back when it is being installed or deleted. */
    private fun change(change: (Installation) -> Installation, saved: () -> Unit = {}, failed: () -> Unit = {}) {
        saving.launch {
            val ok = withContext(writes) {
                store.update(id) { now ->
                    if (now.state == Installation.State.READY || now.state == Installation.State.FAILED) change(now) else null
                } != null
            }
            if (ok) return@launch saved()
            Toast.makeText(context, R.string.distro_failed, Toast.LENGTH_SHORT).show()
            failed()
        }
    }

    private fun lock(on: Boolean) {
        val row = lock ?: return
        val inst = inst ?: return
        fun commit(locked: Boolean) = change({ it.copy(locked = locked) }, saved = {
            // Whoever just locked it is still in it.
            if (locked) DistroLock.grant(id)
        }, failed = { row.checked = !locked })
        if (on) return DistroLock.prepare(activity) { ok -> if (ok) commit(true) else row.checked = false }
        DistroLock.authenticate(activity, str(R.string.lock_prompt_title, DistroRegistry.displayLabel(inst))) { ok -> if (ok) commit(false) else row.checked = true }
    }

    private fun ando(on: Boolean) = change({ it.copy(andoEnabled = on) }, saved = {
        val app = context.applicationContext
        scope.launch(writes) { AndoBrokers.refresh(app) }
    }, failed = { ando?.checked = !on })

    private fun pickMirror() {
        val inst = inst ?: return
        val distro = DistroRegistry.forInstallation(inst) ?: return
        val ids = listOf(null) + distro.mirrorRegions.map { it.id }
        val names = ids.map { (distro.resolveMirrorRegion(it)?.label ?: str(R.string.settings_mirror_region_default)) to null }
        context.pick(str(R.string.distro_mirror), str(R.string.settings_mirror_region_detail), names, ids.indexOf(inst.mirrorRegion).coerceAtLeast(0)) { i ->
            mirror?.isEnabled = false
            scope.launch {
                val app = context.applicationContext
                val error = withContext(writes) { applyMirrorRegion(app, store, id, ids[i]) }
                mirror?.isEnabled = true
                if (error != null) return@launch Toast.makeText(context, str(R.string.settings_mirror_region_failed, error), Toast.LENGTH_LONG).show()
                val hint = ids[i] == CHINA_MIRROR_REGION_ID && withContext(Dispatchers.IO) { !hasCjkFont(store.rootfsDir(id)) }
                if (hint) showCjkFontHint(activity, distro, inst)
            }
        }
    }

    private fun confirmExport(inst: Installation) {
        val delete = CheckBox(context).apply { text = str(R.string.export_dialog_delete_after) }
        val box = FrameLayout(context).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(delete)
        }
        val dialog = context.ask(
            str(R.string.export_dialog_title, DistroRegistry.displayLabel(inst)), str(R.string.export_dialog_message), str(R.string.export_dialog_continue), more = box,
        ) { activity.startActivity(ExportActivity.intentFor(activity, inst.id, delete.isChecked)) }
        delete.setOnCheckedChangeListener { _, on ->
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.apply {
                text = str(if (on) R.string.export_dialog_export_delete else R.string.export_dialog_continue)
                setTextColor(if (on) look.bad else look.accentText)
            }
        }
    }

    private fun confirmDelete(inst: Installation) {
        context.ask(
            str(R.string.distro_info_delete_title, DistroRegistry.displayLabel(inst)),
            str(R.string.distro_info_delete_message), str(R.string.action_delete), danger = true,
        ) {
            Runs.forgetDistro(inst.id)
            InstallationService.startUninstall(activity, inst.id)
            activity.startActivity(LogScreenActivity.intentFor(activity, "uninstall:${inst.id}"))
        }
    }

    companion object {
        /** Upgrades all packages of [id]; [show] gets the run. */
        fun update(activity: TawcActivity, id: String, show: (Int) -> Unit) {
            val inst = Distros.get(id) ?: return
            val command = DistroRegistry.forInstallation(inst)?.upgradeCommand ?: return
            DistroLock.runWhenUnlocked(activity, inst) {
                me.phie.tawc.zerotier.ZtGate.runWhenConnected(activity, id) {
                    Runs.start(activity, id, Run.Kind.UPDATE, activity.getString(R.string.run_updating), command)?.let { show(it.id) }
                }
            }
        }

        private val COLOR_NAMES = mapOf(
            DistroColor.BLUE to R.string.distro_color_blue, DistroColor.GREEN to R.string.distro_color_green, DistroColor.PLUM to R.string.distro_color_plum,
            DistroColor.GOLD to R.string.distro_color_gold, DistroColor.VIOLET to R.string.distro_color_violet, DistroColor.TEAL to R.string.distro_color_teal,
            DistroColor.MOSS to R.string.distro_color_moss, DistroColor.SLATE to R.string.distro_color_slate,
        )

        /** Doors in every color; [pick] hears of a tap. */
        fun colors(context: Context, now: DistroColor, name: () -> String, pick: (DistroColor) -> Unit): FlowRow {
            val flow = FlowRow(context, 6, 6)
            fun show(on: DistroColor) {
                flow.set(DistroColor.entries.map { c ->
                    FrameLayout(context).apply {
                        val door = context.doorView(DoorDrawable(context.tones(c).main, look.bg, DoorDrawable.letterOf(name())), DoorSize.M)
                        addView(door, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                        background = context.pressable(if (c == on) context.tones(c).soft else 0, 18f)
                        foreground = context.focusRing(18f)
                        minimumWidth = dp(66)
                        minimumHeight = dp(70)
                        isSelected = c == on
                        contentDescription = context.getString(COLOR_NAMES.getValue(c))
                        setOnClickListener {
                            pick(c)
                            show(c)
                        }
                    }
                })
            }
            show(now)
            return flow
        }

        private fun nameAndColor(activity: TawcActivity, inst: Installation) {
            val store = InstallationStore(activity)
            nameAndColor(activity, DistroRegistry.displayLabel(inst), DistroColor.of(inst)) { name, color ->
                saving.launch(writes) {
                    store.update(inst.id) { it.copy(label = name.ifEmpty { null }, color = color.key) }
                    SessionService.labelsChanged()
                }
            }
        }

        fun nameAndColor(activity: TawcActivity, now: String, onNow: DistroColor, save: (String, DistroColor) -> Unit) {
            var color = onNow
            val sheet = Sheet(activity, activity.getString(R.string.distro_name_color))
            val name = activity.input(now, activity.getString(R.string.distro_name), android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS)
            sheet.add(activity.label(activity.getString(R.string.distro_name))).add(name)
            sheet.add(activity.label(activity.getString(R.string.distro_color)))
            sheet.add(colors(activity, color, { name.text.toString().ifBlank { "?" } }) { color = it })
            sheet.add(activity.button(activity.getString(R.string.action_save), ButtonKind.MAIN) {
                sheet.close()
                save(name.text.toString().trim(), color)
            }, 20)
            sheet.show()
        }
    }
}

/** What a distro is made of and how much room it takes. */
class StoragePage(host: PageHost, route: Route) : Page(host, route) {
    private val store = InstallationStore(host.activity)
    private var size: Row? = null
    private var hidden: Row? = null
    private var copies: Row? = null
    private var measuring: kotlinx.coroutines.Job? = null

    override fun create(): View {
        val scroll = column()
        val inst = store.load(route.a) ?: return scroll.also { it.post { host.drop(route) } }
        scroll.add(topBar(str(R.string.distro_storage), DistroRegistry.displayLabel(inst)))
        val path = store.rootfsDir(inst.id).absolutePath
        size = context.row(str(R.string.distro_info_row_size), str(R.string.distro_info_computing))
        hidden = context.row(str(R.string.distro_info_row_hidden)).apply {
            visibility = View.GONE
            detailColor = context.look.warn
        }
        copies = context.row(str(R.string.folders_copies)).apply { visibility = View.GONE }
        scroll.add(context.group(size, hidden, copies), 10)
        scroll.add(context.label(str(R.string.storage_system)))
        scroll.add(
            context.group(
                context.row(str(R.string.distro_info_row_distro), context.systemOf(inst)),
                if (inst.libc == me.phie.tawc.install.RootfsFacts.LIBC_MUSL) context.row(str(R.string.import_warn_musl)) else null,
                context.row(
                    str(R.string.distro_info_row_architecture),
                    DistroRegistry.forInstallation(inst)?.linuxArch ?: me.phie.tawc.install.RootfsFacts.linuxArch(inst.arch),
                ),
                context.row(str(R.string.distro_info_row_method), "${inst.method}, ${inst.bootstrapFlavor}"),
                context.row(str(R.string.storage_installed), date(inst.installedAtMillis) + if (inst.installedAtAppVersionCode > 0) ", TAWC ${inst.installedAtAppVersionCode}" else ""),
                inst.importedAtMillis?.let { context.row(str(R.string.distro_info_row_imported), date(it) + (inst.importedFromPackage?.let { p -> " ($p)" } ?: "")) },
            ),
        )
        scroll.add(context.label(str(R.string.storage_where)))
        scroll.add(
            context.group(
                context.row(str(R.string.storage_path), path) { copy(path) },
                context.row(str(R.string.distro_info_row_source), inst.sourceUrl) { copy(inst.sourceUrl) },
            ),
        )
        scroll.add(context.note(str(R.string.storage_copy_hint)).apply { setPadding(dp(6), dp(8), dp(6), 0) })
        return scroll
    }

    private fun date(at: Long): String = if (at > 0) DateFormat.getDateInstance().format(Date(at)) else str(R.string.distro_info_unknown)

    private fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(str(R.string.distro_storage), text))
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
    }

    override fun onShow() {
        val inst = Distros.now(context).firstOrNull { it.id == route.a } ?: return
        if (operationOf(inst) != null) {
            size?.detail = str(R.string.distro_info_size_unavailable)
            return
        }
        measuring = scope.launch {
            // Stops with the page: `du` over a distro is a lot of work.
            val bytes = runInterruptible(Dispatchers.IO) { store.computeSizeBytes(inst.id) }
            val cached = runInterruptible(Dispatchers.IO) { store.computeFolderCopiesBytes(inst.id) }
            copies?.detail = str(R.string.folders_copies_detail, Formatter.formatFileSize(context, cached))
            copies?.visibility = if (cached > 1_000_000) View.VISIBLE else View.GONE
            size?.detail = if (bytes < 0) str(R.string.distro_info_unknown) else Formatter.formatFileSize(context, (bytes - cached).coerceAtLeast(0))
            // Part of the size, though the distro doesn't show it.
            val found = runInterruptible(Dispatchers.IO) { BindShadow.all(store.rootfsDir(inst.id), inst.externalBinds).values }
            if (found.isEmpty()) return@launch
            val files = found.sumOf { it.files }.toInt()
            hidden?.detail = context.resources.getQuantityString(R.plurals.distro_info_hidden, files, files, Formatter.formatFileSize(context, found.sumOf { it.bytes }))
            hidden?.visibility = View.VISIBLE
        }
    }

    override fun onHide() {
        measuring?.cancel()
    }
}
