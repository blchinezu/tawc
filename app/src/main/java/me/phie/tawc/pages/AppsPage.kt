package me.phie.tawc.pages

import android.content.Intent
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.apk.InstallApkActivity
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.OpenApps
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.launcher.TileGroup
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.Chip
import me.phie.tawc.ui.DoorSize
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.Strip
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.door
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dot
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.dropDown
import me.phie.tawc.ui.emptyState
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.look
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.row
import me.phie.tawc.ui.symbolView
import me.phie.tawc.ui.tones
import me.phie.tawc.update.Release
import me.phie.tawc.update.Updates

/** The apps of one distro: a tile for everything it can start (notes/home.md). */
class AppsPage(host: PageHost, route: Route) : Page(host, route) {
    private val askBrowser: ActivityResultLauncher<Intent> = asks("browser", ActivityResultContracts.StartActivityForResult()) { actions.reportBrowser() }
    private val actions: TileActions = TileActions(
        activity, scope, { askBrowser.launch(it) }, { distro, e -> openApp(distro, e) }, { distro, e -> open(GroupPage.fresh(distro, tile = e.id)) }, { open(Route(Route.Kind.LOG, it.toString())) },
    )

    private val groupActions = GroupActions(activity) { open(it) }

    /** What stands in for the tiles of a group that shows none, by group. */
    private val hints = HashMap<String, Row>()

    private val chips by lazy { Strip(context, 6, 16) }
    private val findWord by lazy { TextView(context) }
    private val find by lazy { findRow() }
    private val head by lazy { LinearLayout(context).apply {
            clipChildren = false
            gravity = Gravity.CENTER_VERTICAL
        } }
    private val hiddenRow by lazy {
        context.row("", icon = R.drawable.sym_visibility) {
            showHidden = !showHidden
            show()
        }.also { it.corners(first = true, last = true) }
    }
    private val message by lazy { FrameLayout(context) }
    private val grid by lazy {
        TileGrid(
            context, { e -> distro?.let { actions.launch(it.id, e) } }, { v, e -> distro?.let { actions.menu(v, it.id, e) } },
            { v, g -> distro?.let { groupActions.menu(v, it.id, g) } },
        )
    }

    /** A newer TAWC, until it is installed or put away. */
    private var update: View? = null

    private var distro: Installation? = null
    private var entries: List<LauncherEntry>? = null
    private var showHidden = false
    private var following: Job? = null
    private var messageOf: Any? = null

    /** What [head] shows. */
    private var headOf: Any? = null

    override fun create(): View {
        follow(Distros.all) { refresh() }
        follow(OpenDistro.changed) { refresh() }
        follow(Updates.offered) {
            update = it?.let(::updateCard)
            show()
        }
        follow(DistroFacts.changes()) {
            if (view.isAttachedToWindow) {
                showHead(Distros.now(context))
                show()
            }
        }
        return grid
    }

    override fun onShow() {
        // Locked again, or unlocked, while TAWC wasn't in front.
        refresh()
        distro?.let { AppLists.refresh(it.id) }
    }

    override fun onDestroy() = AppLists.unwatch(this)

    override fun onBeside() {
        showHead(Distros.now(context))
    }

    private fun refresh() {
        val all = Distros.now(context)
        val now = OpenDistro.resolve(all)
        if (now?.id != distro?.id) {
            showHidden = false
            hints.clear()
            entries = now?.let { AppLists.of(it.id).value }
            following?.cancel()
            if (now != null) {
                AppLists.watch(now.id, this)
                following = scope.launch {
                    launch { AppLists.groups(now.id).collect { show() } }
                    AppLists.of(now.id).collect {
                        entries = it
                        show()
                    }
                }
                grid.scrollToPosition(0)
            }
        }
        distro = now
        showHead(all)
        show()
    }

    /** The line on top: the distros side by side where there is room for all, else the open one, which unfolds the others. */
    private fun showHead(all: List<Installation>) {
        val room = context.resources.configuration.screenWidthDp - (if (host.wide) 104 else 0) - (if (host.shownBeside(Place.APPS)?.besideApps == true) 431 else 0)
        val wide = room >= 860
        val now = listOf(room, all.map { listOf(it, it.id == distro?.id, DistroLock.isOpenNow(it.id), DistroFacts.isRunning(it.id)) })
        if (now == headOf) return
        headOf = now
        for (v in listOf(chips, find)) (v.parent as? ViewGroup)?.removeView(v)
        head.removeAllViews()
        findWord.text = str(if (wide) R.string.apps_search else R.string.apps_search_short)
        if (wide) {
            val views = all.map { inst -> distroChip(inst) { OpenDistro.set(inst.id) } }
            chips.set(views)
            views.firstOrNull { it.on }?.let(chips::reveal)
            head.addView(chips, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            head.addView(find, LinearLayout.LayoutParams(context.dp(440), WRAP_CONTENT).also { it.marginEnd = context.dp(16) })
            return
        }
        distro?.let { inst ->
            val chip = distroChip(inst) {}
            // Leaves the search what its word needs.
            chip.maxText((room - 293).coerceIn(48, 220))
            if (all.size > 1) {
                chip.trailing(context.symbolView(R.drawable.sym_expand_more, context.tones(inst).ink), 20, gap = 2)
                chip.setPaddingRelative(chip.paddingStart, 0, context.dp(8), 0)
                chip.contentDescription = str(R.string.apps_pick_distro, DistroRegistry.displayLabel(inst))
                chip.setOnClickListener { pickDistro(it, all) }
            } else {
                chip.setOnClickListener(null)
                chip.isClickable = false
                chip.isFocusable = false
            }
            head.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(52)).also { it.marginStart = context.dp(16) })
        }
        head.addView(find, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = context.dp(8); it.marginEnd = context.dp(16) })
    }

    private fun distroChip(inst: Installation, pick: () -> Unit): Chip {
        val tones = context.tones(inst)
        return Chip(context, DistroRegistry.displayLabel(inst), context.doorView(inst), tones.soft, tones.ink).apply {
            on = inst.id == distro?.id
            if (inst.locked && !DistroLock.isOpenNow(inst.id)) trailing(context.symbolView(R.drawable.sym_lock), 16)
            else if (DistroFacts.isRunning(inst.id)) trailing(context.dot(), 8)
            setOnClickListener { if (!on) pick() }
        }
    }

    private fun pickDistro(anchor: View, all: List<Installation>) {
        var window: PopupWindow? = null
        window = context.dropDown(anchor, all.map { inst ->
            distroChip(inst) {}.apply {
                spread()
                setOnClickListener {
                    window?.dismiss()
                    if (!on) OpenDistro.set(inst.id)
                }
            }
        })
    }

    private fun findRow(): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = context.pressable(look.card, 26f, 26f, look.edge)
            foreground = context.focusRing(26f)
            setPadding(dp(14), 0, dp(8), 0)
            contentDescription = str(R.string.apps_search)
            addView(context.symbolView(R.drawable.sym_search), LinearLayout.LayoutParams(dp(22), dp(22)).also { it.marginEnd = dp(8) })
            addView(findWord.apply {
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
        addButton?.contentDescription = str(R.string.apps_add, name)
        val items = ArrayList<TileGrid.Item>()
        items += TileGrid.Item.Fixed(head, bleed = true)
        update?.let { items += TileGrid.Item.Fixed(it, top = 10) }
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
        val list = entries
        if (list != null) {
            val up = OpenApps.all.value.filter { it.installId == inst.id }.mapTo(HashSet()) { it.entryId }
            val shown = list.filter { showHidden || !it.hidden }
            val groups = AppLists.groups(inst.id).value
            for ((group, of) in TileGroup.split(shown, groups)) {
                items += TileGrid.Item.Label(group, group.title(context))
                if (of.isEmpty()) items += TileGrid.Item.Fixed(hint(inst.id, group, list.any { TileGroup.of(it, groups) == group.id }))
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
        if (items.any { (it as? TileGrid.Item.Label)?.group?.id == GroupPage.added }) {
            GroupPage.added = null
            grid.scrollToPosition(0)
        }
    }

    /** An own group without tiles to show stays: nothing else leads to it. */
    private fun hint(distro: String, group: TileGroup, hidden: Boolean): Row = hints.getOrPut(group.id) {
        context.row("", icon = R.drawable.sym_add) { groupActions.edit(distro, group) }.also { it.corners(first = true, last = true) }
    }.apply {
        title = str(if (hidden) R.string.apps_group_hidden else R.string.apps_group_empty)
        detail = str(R.string.apps_group_choose)
    }

    private fun updateCard(new: Release): View {
        val more = TextView(context).apply {
            text = new.changes.joinToString("\n") { "- $it" }
            look(14f, look.muted)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (new.changes.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener { maxLines = if (maxLines == 3) Int.MAX_VALUE else 3 }
        }
        val title = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.symbolView(R.drawable.sym_update, look.accentText), LinearLayout.LayoutParams(dp(22), dp(22)).also { it.marginEnd = dp(10) })
            addView(TextView(context).apply {
                text = str(R.string.update_available, new.version)
                look(16f, look.ink, 600)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(context.button(str(R.string.apk_update), ButtonKind.MAIN, small = true) { activity.startActivity(InstallApkActivity.ofUpdate(activity)) })
            addView(context.iconButton(R.drawable.sym_close, str(R.string.update_dismiss), look.muted) { Updates.dismiss(new) })
        }
        return context.card(title, more, radius = 22f, pad = 14)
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
                if (ok) DistroLock.noteAnswer(inst.id)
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
        sheet.add(
            context.group(context.row(str(R.string.add_group), str(R.string.add_group_detail), R.drawable.sym_grid_view, onClick = then { open(GroupPage.fresh(inst.id)) })),
            12,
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
