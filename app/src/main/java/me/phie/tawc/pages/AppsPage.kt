package me.phie.tawc.pages

import android.content.Intent
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.OpenApp
import me.phie.tawc.launcher.OpenApps
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.Chip
import me.phie.tawc.ui.DoorSize
import me.phie.tawc.ui.FlowRow
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.Strip
import me.phie.tawc.ui.button
import me.phie.tawc.ui.door
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dot
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.emptyState
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.group
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.row
import me.phie.tawc.ui.symbolView
import me.phie.tawc.ui.tones

/** The apps of one distro: what is open, then a tile for everything it can start (notes/home.md). */
class AppsPage(host: PageHost, route: Route) : Page(host, route) {
    private val askBrowser: ActivityResultLauncher<Intent> = asks("browser", ActivityResultContracts.StartActivityForResult()) { actions.reportBrowser() }
    private val actions: TileActions = TileActions(
        activity, scope, { askBrowser.launch(it) }, { distro, e -> openApp(distro, e) }, { open(Route(Route.Kind.LOG, it.toString())) },
    )

    private val chips by lazy { Strip(context, 6, 16) }
    private val factsLine by lazy {
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(42)
            setPadding(dp(6), dp(7), dp(6), dp(9))
            background = context.pressable(0, 14f)
            foreground = context.focusRing(14f)
            addView(facts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(context.symbolView(R.drawable.sym_chevron_right), LinearLayout.LayoutParams(dp(18), dp(18)))
            setOnClickListener { distro?.let { open(Route.distro(it.id)) } }
        }
    }
    private val facts by lazy { FlowRow(context, 14) }
    private val find by lazy { findRow() }
    private val head by lazy { LinearLayout(context).apply { clipChildren = false } }
    private val opened by lazy { Strip(context, 8, 16) }
    private val openedLabel by lazy { context.label(str(R.string.apps_open_now)) }
    private val hiddenRow by lazy {
        context.row("", icon = R.drawable.sym_visibility) {
            showHidden = !showHidden
            show()
        }.also { it.corners(first = true, last = true) }
    }
    private val message by lazy { FrameLayout(context) }
    private val grid by lazy {
        TileGrid(context, { e -> distro?.let { actions.launch(it.id, e) } }, { v, e -> distro?.let { actions.menu(v, it.id, e) } })
    }

    private var distro: Installation? = null
    private var entries: List<LauncherEntry>? = null
    private var showHidden = false
    private var following: Job? = null
    private var messageOf: Any? = null

    override fun create(): View {
        follow(Distros.all) { refresh() }
        follow(OpenDistro.changed) { refresh() }
        follow(DistroFacts.changes()) { if (view.isAttachedToWindow) show() }
        return grid
    }

    override fun onShow() {
        // Locked again, or unlocked, while TAWC wasn't in front.
        refresh()
        distro?.let { AppLists.refresh(it.id) }
    }

    override fun onDestroy() = AppLists.unwatch(this)

    override fun onBeside() {
        layoutHead()
    }

    private fun refresh() {
        val all = Distros.now(context)
        val now = OpenDistro.resolve(all)
        if (now?.id != distro?.id) {
            showHidden = false
            entries = now?.let { AppLists.of(it.id).value }
            following?.cancel()
            if (now != null) {
                AppLists.watch(now.id, this)
                following = scope.launch {
                    AppLists.of(now.id).collect {
                        entries = it
                        show()
                    }
                }
                grid.scrollToPosition(0)
            }
        }
        distro = now
        showChips(all)
        show()
    }

    private fun showChips(all: List<Installation>) {
        var chosen: View? = null
        chips.set(all.map { inst ->
            val tones = context.tones(inst)
            Chip(context, DistroRegistry.displayLabel(inst), context.doorView(inst), tones.soft, tones.ink).apply {
                this.on = inst.id == distro?.id
                if (this.on) chosen = this
                if (inst.locked && !DistroLock.isOpenNow(inst.id)) trailing(context.symbolView(R.drawable.sym_lock), 16)
                else if (DistroFacts.isRunning(inst.id)) trailing(context.dot(), 8)
                setOnClickListener {
                    if (!this.on) OpenDistro.set(inst.id)
                }
            }
        })
        chosen?.let(chips::reveal)
        layoutHead()
    }

    private fun layoutHead() {
        // The search beside the chips where there is room for both.
        val room = context.resources.configuration.screenWidthDp - (if (host.wide) 104 else 0) - (if (host.shownBeside(Place.APPS)?.kind == Route.Kind.APP) 431 else 0)
        val line = room >= 860
        if (head.childCount == 2 && (head.orientation == LinearLayout.HORIZONTAL) == line) return
        head.removeAllViews()
        for (v in listOf(chips, find)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        head.orientation = if (line) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        head.gravity = Gravity.CENTER_VERTICAL
        if (line) {
            head.addView(chips, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(find, LinearLayout.LayoutParams(context.dp(440), WRAP_CONTENT).also { it.marginEnd = context.dp(16) })
        } else {
            head.addView(chips, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            head.addView(find, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.setMargins(context.dp(16), context.dp(8), context.dp(16), 0) })
        }
    }

    private fun findRow(): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = context.pressable(look.card, 26f, 26f, look.edge)
            foreground = context.focusRing(26f)
            setPadding(dp(18), 0, dp(14), 0)
            addView(context.symbolView(R.drawable.sym_search), LinearLayout.LayoutParams(dp(22), dp(22)).also { it.marginEnd = dp(12) })
            addView(TextView(context).apply {
                text = str(R.string.apps_search)
                look(16f, look.muted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            setOnClickListener { open(Route(Route.Kind.SEARCH)) }
        }, LinearLayout.LayoutParams(0, dp(52), 1f))
        addView(ImageView(context).apply {
            setImageDrawable(context.symbolView(R.drawable.sym_add, look.onAccent).drawable)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = context.pressable(look.accent, 18f)
            foreground = context.focusRing(18f)
            isFocusable = true
            setOnClickListener { distro?.let(::add) }
        }.also { addButton = it }, LinearLayout.LayoutParams(dp(52), dp(52)).also { it.marginStart = dp(8) })
    }

    private var addButton: View? = null

    private fun show() {
        val inst = distro ?: return
        val name = DistroRegistry.displayLabel(inst)
        factsLine.contentDescription = str(R.string.distro_facts_about, name)
        facts.set(DistroFacts.views(context, inst))
        addButton?.contentDescription = str(R.string.apps_add, name)
        val items = ArrayList<TileGrid.Item>()
        items += TileGrid.Item.Fixed(head, bleed = true)
        val ready = inst.state == Installation.State.READY
        val open = ready && DistroLock.allows(activity, inst)
        // Whoever is in a locked distro stays in it until TAWC leaves the foreground.
        if (open && inst.locked && isShown) DistroLock.grant(inst.id)
        find.visibility = if (open) View.VISIBLE else View.GONE
        if (!open) {
            showMessage(inst, name, ready)
            items += TileGrid.Item.Fixed(message)
            grid.show(items)
            return
        }
        items += TileGrid.Item.Fixed(factsLine)
        val windows = OpenApps.all.value.filter { it.installId == inst.id }
        if (windows.isNotEmpty()) {
            opened.set(windows.map(::card))
            items += TileGrid.Item.Fixed(openedLabel)
            items += TileGrid.Item.Fixed(opened, bleed = true)
        }
        val list = entries
        if (list != null) {
            val up = windows.mapTo(HashSet()) { it.entryId }
            val shown = list.filter { showHidden || !it.hidden }
            for ((group, of) in shown.groupBy(TileGroup::of).toSortedMap()) {
                items += TileGrid.Item.Label(str(group.title))
                of.mapTo(items) { TileGrid.Item.Tile(it, it.id in up) }
            }
            if (shown.isEmpty()) {
                if (messageOf != NO_APPS) {
                    messageOf = NO_APPS
                    message.removeAllViews()
                    message.addView(context.emptyState(null, 0, 0, str(R.string.apps_none_title), str(R.string.apps_none_text)))
                }
                items += TileGrid.Item.Fixed(message)
            }
            val hidden = list.count { it.hidden }
            if (hidden > 0) {
                hiddenRow.symbol(if (showHidden) R.drawable.sym_visibility_off else R.drawable.sym_visibility)
                hiddenRow.title = if (showHidden) str(R.string.apps_hide_hidden) else context.resources.getQuantityString(R.plurals.apps_hidden, hidden, hidden)
                items += TileGrid.Item.Fixed(hiddenRow, top = 18)
            }
        }
        grid.show(items)
    }

    /** An open window: a tap brings it to the front. */
    private fun card(app: OpenApp): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = context.pressable(look.card, 20f, 20f, look.edge)
        foreground = context.focusRing(20f)
        setPadding(dp(11), dp(10), dp(14), dp(10))
        val entry = entries?.firstOrNull { it.id == app.entryId }
        val icon = AppIcon(context, AppIcons.SMALL)
        if (entry != null) icon.show(entry) else icon.show(app.iconPath, app.terminal)
        addView(icon)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = app.name
                look(14.5f, look.ink, 550)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(context).apply {
                text = app.state(context)
                look(12.5f, look.muted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }, LinearLayout.LayoutParams(dp(110), WRAP_CONTENT).also { it.marginStart = dp(11) })
        setOnClickListener { OpenApps.toFront(context, app) }
        if (entry != null) {
            setOnLongClickListener {
                actions.menu(it, app.installId, entry)
                true
            }
            setOnContextClickListener {
                actions.menu(it, app.installId, entry)
                true
            }
        }
    }

    // ---- when there are no tiles to show ----------------------------------

    private fun showMessage(inst: Installation, name: String, ready: Boolean) {
        val now = listOf(inst.id, inst.state, inst.failure, ready)
        if (messageOf == now) return
        messageOf = now
        message.removeAllViews()
        message.addView(
            if (ready) {
                context.emptyState(
                    context.door(inst, locked = true), DoorSize.L.width, DoorSize.L.height, str(R.string.apps_locked_title, name), str(R.string.apps_locked_text),
                    context.button(str(R.string.lock_unlock), ButtonKind.MAIN, R.drawable.sym_fingerprint) { unlock(inst) },
                )
            } else {
                val state = when (inst.state) {
                    Installation.State.INSTALLING, Installation.State.UNINSTALLING -> context.stateOf(inst).orEmpty()
                    else -> str(R.string.apps_not_ready, name)
                }
                val op = when (inst.state) {
                    Installation.State.INSTALLING -> if (me.phie.tawc.ops.OperationsRegistry.get("import:${inst.id}") != null) "import" else "install"
                    Installation.State.UNINSTALLING -> "uninstall"
                    else -> null
                }
                context.emptyState(
                    context.door(inst), DoorSize.L.width, DoorSize.L.height, state, inst.failure,
                    if (op != null) context.button(str(R.string.apps_show_log)) { activity.startActivity(LogScreenActivity.intentFor(activity, "$op:${inst.id}")) }
                    else context.button(str(R.string.apps_open_distro)) { open(Route.distro(inst.id)) },
                )
            },
        )
        if (ready && isShown) unlock(inst)
    }

    /** Opens [inst] if a program of it runs, else asks. */
    private fun unlock(inst: Installation) {
        if (unlocking) return
        unlocking = true
        scope.launch {
            if (withContext(Dispatchers.IO) { DistroLock.hasPrograms(context.applicationContext, inst) }) return@launch unlocked(inst)
            // Another one was picked meanwhile.
            if (distro?.id != inst.id || !isShown) {
                unlocking = false
                return@launch
            }
            DistroLock.authenticate(activity, str(R.string.lock_prompt_title, DistroRegistry.displayLabel(inst))) { ok ->
                if (ok) unlocked(inst) else unlocking = false
            }
        }
    }

    private var unlocking = false

    private fun unlocked(inst: Installation) {
        unlocking = false
        DistroLock.grant(inst.id)
        if (!activity.isDestroyed) refresh()
    }

    private fun openApp(distro: String, e: LauncherEntry) = open(Route.app(distro, e.id))

    // ---- adding ------------------------------------------------------------

    private fun add(inst: Installation) {
        val name = DistroRegistry.displayLabel(inst)
        val sheet = Sheet(context, str(R.string.apps_add, name), str(R.string.add_sub))
        fun then(action: () -> Unit): () -> Unit = {
            sheet.close()
            action()
        }
        fun new(kind: NewTile) = then { open(Route(Route.Kind.APP, inst.id, "", kind.name)) }
        val tawcroot = inst.method == me.phie.tawc.install.TawcrootMethod.KEY
        sheet.add(
            context.group(
                context.row(str(R.string.add_program), str(R.string.add_program_detail), R.drawable.sym_apps, onClick = then { open(Route(Route.Kind.INSTALL_APPS, inst.id)) })
                    .takeIf { tawcroot && DistroRegistry.forInstallation(inst)?.appFamily != null },
                context.row(str(R.string.add_website), str(R.string.add_website_detail), R.drawable.sym_globe, onClick = new(NewTile.WEBSITE)),
                context.row(str(R.string.add_ssh), str(R.string.add_ssh_detail), R.drawable.sym_dns, onClick = new(NewTile.SSH)).takeIf { tawcroot },
                context.row(str(R.string.add_command), str(R.string.add_command_detail, name), R.drawable.sym_terminal, onClick = new(NewTile.COMMAND)),
            ),
            6,
        )
        sheet.show()
    }

    /** Typing with nothing focused searches. */
    override fun onKey(event: KeyEvent): Boolean {
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        val c = event.unicodeChar
        if (c == 0 || Character.isISOControl(c) || Character.isWhitespace(c) || distro?.let { DistroLock.allows(activity, it) } != true) return false
        open(Route(Route.Kind.SEARCH, String(Character.toChars(c))))
        return true
    }

    private companion object {
        const val NO_APPS = "none"
    }
}
