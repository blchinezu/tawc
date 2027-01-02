package me.phie.tawc.pages

import android.annotation.SuppressLint
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.TileGroup
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.sync.SyncConfig
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.MenuRow
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.SearchField
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.checkRow
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.menu
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.symbol
import me.phie.tawc.ui.type

private const val NAME_TYPE = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES

/** What can be done with the groups of a distro's apps (notes/home.md, "Groups"). */
internal class GroupActions(private val activity: TawcActivity, private val open: (Route) -> Unit) {
    /** The menu of a group's name. */
    fun menu(anchor: View, distro: String, group: TileGroup) = activity.menu(
        anchor,
        listOfNotNull(
            MenuRow(R.drawable.sym_edit, if (group.own) R.string.group_edit else R.string.group_rename) { edit(distro, group) },
            MenuRow(R.drawable.sym_drag_handle, R.string.groups_arrange) { open(Route(Route.Kind.GROUPS, distro)) },
            MenuRow(R.drawable.sym_delete, R.string.editor_delete, 1, danger = true) { delete(activity, distro, group) }.takeIf { group.own },
        ),
        Gravity.START,
    )

    /** Its name and tiles; an automatic one has only a name to change. */
    fun edit(distro: String, group: TileGroup) {
        val kind = group.kind ?: return open(GroupPage.fresh(distro, group.id))
        val usual = activity.getString(kind.title)
        activity.type(
            activity.getString(R.string.group_rename), activity.getString(R.string.group_rename_detail, usual), group.name.orEmpty(), usual, NAME_TYPE,
            check = { typed -> if (isTaken(activity, AppLists.groups(distro).value, typed, group.id)) activity.getString(R.string.group_taken) else null },
        ) { typed ->
            val name = TileGroup.cleanName(typed)?.takeIf { it != usual }
            AppLists.changeGroups(distro) { all -> all.map { if (it.id == group.id) TileGroup(it.id, name) else it } }
            change(activity, distro) { it.withGroup(group.id, name) }
        }
    }

    companion object {
        /** Another group than [id] is called that. */
        fun isTaken(activity: TawcActivity, groups: List<TileGroup>, name: String, id: String): Boolean =
            groups.any { it.id != id && TileGroup.sameName(it.title(activity), name) }

        fun delete(activity: TawcActivity, distro: String, group: TileGroup, done: () -> Unit = {}) = activity.ask(
            activity.getString(R.string.tile_delete_title, group.title(activity)), activity.getString(R.string.group_delete_text),
            activity.getString(R.string.editor_delete), danger = true,
        ) {
            change(activity, distro, done) { it.withoutGroup(group.id) }
        }

        /** Stores what [to] makes of the tiles, and shows it. Survives the page it was tapped on. */
        fun change(activity: TawcActivity, distro: String, done: () -> Unit = {}, to: (LauncherEntries) -> LauncherEntries) {
            val app = activity.applicationContext
            saving.launch {
                val result = withContext(writes) { runCatching { LauncherStore(app).update(distro) { s, _ -> to(s) } } }
                result.onFailure { Log.w("tawc", "launcher: $it") }
                AppLists.refresh(distro)
                if (result.getOrNull() != null) return@launch done()
                Toast.makeText(app, app.getString(R.string.editor_save_failed, result.exceptionOrNull()?.message.orEmpty()), Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** One of the user's own groups: its name and which tiles are in it. */
class GroupPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    /** Empty: a new one. */
    private val id = route.b

    /** What was typed and ticked so far: the page is made again when the window changes. */
    private class Draft(val name: String, val inside: Set<String>) {
        var typed = name
        val ticked = LinkedHashSet(inside)
        /** Ticked from the start, but not in it yet. */
        var given: String? = null
        val changed get() = typed.trim() != name || ticked != inside
    }

    private class Shown(val row: Row, val entry: LauncherEntry)

    private lateinit var scroll: PageColumn
    private lateinit var save: View
    private val search by lazy { SearchField(context, str(R.string.group_search)) { show() } }
    private val insideLabel by lazy { context.label(str(R.string.group_inside)) }
    private val othersLabel by lazy { context.label(str(R.string.group_others)) }
    private val allLabel by lazy { context.label(str(R.string.group_tiles)) }
    private val inside by lazy { RowGroup(context) }
    private val others by lazy { RowGroup(context) }
    private val empty by lazy { context.note("").apply { setPadding(dp(6), dp(18), dp(6), 0) } }
    private val taken by lazy { context.note(str(R.string.group_taken), context.look.bad).apply { setPadding(dp(6), dp(6), dp(6), 0) } }

    private var groups: List<TileGroup> = emptyList()
    private var first: List<Shown> = emptyList()
    private var rest: List<Shown> = emptyList()
    private var draft: Draft? = null
    private val newId = SyncConfig.newId(8)

    override fun create(): View {
        scroll = column()
        val inst = InstallationStore(context).load(distro)
        val bar = topBar(str(if (id.isEmpty()) R.string.group_new else R.string.group_edit), inst?.let { DistroRegistry.displayLabel(it) })
        scroll.add(bar)
        save = context.button(str(if (id.isEmpty()) R.string.app_add else R.string.action_save), ButtonKind.MAIN) { save() }.apply { isEnabled = false }
        if (inst == null || inst.state != Installation.State.READY || !DistroLock.allows(context, inst)) return scroll.also { it.post { host.drop(route) } }
        scope.launch {
            val (kept, list) = withContext(Dispatchers.IO) {
                // As they are now, not as they were read last.
                LauncherStore(context).load(distro) to runCatching { LauncherEntry.list(context, inst) }.getOrDefault(emptyList())
            }
            groups = kept?.allGroups ?: return@launch host.drop(route)
            val here = groups.firstOrNull { it.id == id }
            // Deleted meanwhile, maybe on another device.
            if (id.isNotEmpty() && here == null) return@launch host.drop(route)
            here?.let { g ->
                bar.action(context.iconButton(R.drawable.sym_delete, str(R.string.editor_delete)) {
                    GroupActions.delete(activity, distro, g) { leave() }
                })
            }
            fill(here, list)
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(object : LinearLayout(context) {
                // As wide as the list above.
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                    super.onMeasure(scroll.widthFor(widthMeasureSpec), heightMeasureSpec)
            }.apply {
                setPadding(scroll.column.paddingLeft, dp(10), scroll.column.paddingRight, dp(12))
                addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun fill(here: TileGroup?, list: List<LauncherEntry>) {
        val d = drafts.getOrPut(route) {
            Draft(here?.name.orEmpty(), list.filter { id.isNotEmpty() && TileGroup.of(it, groups) == id }.mapTo(HashSet()) { it.id }).apply {
                given = route.c.ifEmpty { null }?.also { ticked += it }
            }
        }
        draft = d
        val name = context.input(d.typed, str(R.string.group_name_hint), NAME_TYPE)
        name.doAfterTextChanged {
            d.typed = it.toString()
            check()
        }
        val (a, b) = list.map { e -> Shown(row(e, d), e) }.partition { it.entry.id in d.inside || it.entry.id == d.given }
        first = a
        rest = b
        scroll.add(context.label(str(R.string.editor_field_name)))
        scroll.add(name).add(taken).add(search, 18)
        scroll.add(insideLabel).add(inside).add(othersLabel).add(allLabel).add(others).add(empty)
        show()
        check()
        if (d.typed.isEmpty()) name.requestFocus()
    }

    private fun row(e: LauncherEntry, d: Draft): Row {
        lateinit var row: Row
        row = context.checkRow(e.name.ifEmpty { e.id }, where(e, d), e.id in d.ticked) { on ->
            if (on) d.ticked += e.id else d.ticked -= e.id
            row.detail = where(e, d)
            check()
        }
        return row.leading(AppIcon(context, AppIcons.SMALL).show(e))
    }

    /** Where the tile is, unless that is here. */
    private fun where(e: LauncherEntry, d: Draft): String? {
        if (e.id in d.ticked) return if (e.hidden) str(R.string.group_hidden) else null
        // One that is taken out goes to those of its kind.
        val place = if (e.id in d.inside) TileGroup.Kind.of(e).id else TileGroup.of(e, groups)
        return str(if (e.hidden) R.string.group_in_hidden else R.string.group_in, groups.first { it.id == place }.title(context))
    }

    private fun show() {
        val q = search.text.trim()
        fun fits(s: Shown) = q.isEmpty() || SearchWords.matches(q, "${s.entry.name} ${s.entry.id}")
        val a = first.filter(::fits)
        val b = rest.filter(::fits)
        inside.set(a.map { it.row })
        others.set(b.map { it.row })
        fun View.show(on: Boolean) {
            visibility = if (on) View.VISIBLE else View.GONE
        }
        insideLabel.show(a.isNotEmpty())
        othersLabel.show(b.isNotEmpty() && first.isNotEmpty())
        allLabel.show(b.isNotEmpty() && first.isEmpty())
        empty.show(a.isEmpty() && b.isEmpty())
        empty.text = if (q.isEmpty()) str(R.string.apps_none_title) else str(R.string.search_none, q)
    }

    private fun check() {
        val typed = draft?.typed.orEmpty()
        val no = GroupActions.isTaken(activity, groups, typed, id)
        taken.visibility = if (no) View.VISIBLE else View.GONE
        save.isEnabled = !no && TileGroup.cleanName(typed) != null
    }

    private fun save() {
        val d = draft ?: return
        val name = TileGroup.cleanName(d.typed) ?: return
        val into = id.ifEmpty { newId }
        val add = d.ticked - d.inside
        val remove = d.inside - d.ticked
        save.isEnabled = false
        GroupActions.change(activity, distro, {
            if (id.isEmpty()) added = into
            leave()
        }) { s ->
            // Moved on elsewhere meanwhile: it stays there.
            s.withGroup(into, name).inGroup(remove.filter { s.fields(it)?.group == into }, null).inGroup(add, into)
        }
        save.postDelayed({ check() }, 1000)
    }

    private fun leave() {
        drafts.remove(route)
        if (!activity.isDestroyed) host.drop(route)
    }

    override fun onBack(): Boolean {
        if (draft?.changed != true) {
            drafts.remove(route)
            return false
        }
        context.ask(str(R.string.editor_discard_confirm), null, str(R.string.editor_discard), danger = true, no = str(R.string.editor_keep_editing)) {
            drafts.remove(route)
            draft = null
            host.back()
        }
        return true
    }

    companion object {
        private val drafts = HashMap<Route, Draft>()

        /** The group that was just made: Apps scrolls up to it. */
        internal var added: String? = null

        /** The page of [group], or of a new one that starts with [tile], without what was typed there before. */
        fun fresh(distro: String, group: String = "", tile: String = ""): Route = Route(Route.Kind.GROUP, distro, group, tile).also { drafts.remove(it) }
    }
}

/** All groups of a distro's apps, to put into another order. */
class GroupsPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private val actions = GroupActions(activity) { open(it) }
    private val list = Rows()
    private val drag = ItemTouchHelper(Drag())

    override fun create(): View {
        val scroll = column()
        val inst = InstallationStore(context).load(distro)
        scroll.add(topBar(str(R.string.groups_title), inst?.let { DistroRegistry.displayLabel(it) }))
        if (inst == null || inst.state != Installation.State.READY || !DistroLock.allows(context, inst)) return scroll.also { it.post { host.drop(route) } }
        scroll.add(context.note(str(R.string.groups_text)).apply { setPadding(dp(6), 0, dp(6), dp(10)) })
        scroll.add(RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = list
            isNestedScrollingEnabled = false
            clipChildren = false
            drag.attachToRecyclerView(this)
        })
        scroll.add(context.button(str(R.string.group_new), ButtonKind.TEXT, R.drawable.sym_add) { open(GroupPage.fresh(distro)) }, 8)
        follow(combine(AppLists.groups(distro), AppLists.of(distro)) { groups, tiles -> groups to tiles.orEmpty() }) { (groups, tiles) -> list.show(groups, tiles) }
        return scroll
    }

    override fun onShow() = AppLists.refresh(distro)

    private fun store(order: List<String>) {
        AppLists.changeGroups(distro) { TileGroup.arranged(it, order) }
        GroupActions.change(activity, distro) { it.withGroupOrder(order) }
    }

    private class Holder(val frame: LinearLayout) : RecyclerView.ViewHolder(frame) {
        fun lift(up: Boolean) {
            (frame.getChildAt(0) as? Row)?.chosen = up
            val scale = if (up) 1.02f else 1f
            frame.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
        }
    }

    private inner class Rows : RecyclerView.Adapter<Holder>() {
        val groups = ArrayList<TileGroup>()
        private var counts: Map<String, Int> = emptyMap()
        var dragging = false

        fun show(now: List<TileGroup>, tiles: List<LauncherEntry>) {
            // What comes in between is read again after the drop.
            if (dragging) return
            val counted = tiles.groupingBy { TileGroup.of(it, now) }.eachCount()
            if (now == groups && counted == counts) return
            groups.clear()
            groups += now
            counts = counted
            notifyDataSetChanged()
        }

        fun move(from: Int, to: Int) {
            groups.add(to, groups.removeAt(from))
            notifyItemMoved(from, to)
        }

        fun store() = store(groups.map { it.id })

        override fun getItemCount() = groups.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(LinearLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = dp(8) }
        })

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val group = groups[position]
            val count = counts[group.id] ?: 0
            val name = group.title(context)
            val row = context.row(name, if (count == 0) str(if (group.own) R.string.group_own_no_tiles else R.string.group_no_tiles) else context.resources.getQuantityString(R.plurals.group_count, count, count)) {
                actions.edit(distro, group)
            }
            val handle = ImageView(context).apply {
                setImageDrawable(context.symbol(R.drawable.sym_drag_handle))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) drag.startDrag(holder)
                    true
                }
            }
            row.trailing(handle, 48)
            row.setPadding(row.paddingLeft, context.dp(4), context.dp(4), context.dp(4))
            row.corners(first = true, last = true)
            fun step(label: Int, by: Int) = ViewCompat.addAccessibilityAction(row, str(label)) { _, _ ->
                val at = holder.adapterPosition
                (at >= 0 && at + by in groups.indices).also {
                    if (!it) return@also
                    move(at, at + by)
                    store()
                }
            }
            step(R.string.group_up, -1)
            step(R.string.group_down, 1)
            holder.frame.removeAllViews()
            holder.frame.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** By the handle, or after a long press anywhere on the row. */
    private inner class Drag : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        private var before: List<String> = emptyList()

        override fun onMove(view: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            list.move(from.adapterPosition, to.adapterPosition)
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {}

        override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, state: Int) {
            super.onSelectedChanged(holder, state)
            if (state != ItemTouchHelper.ACTION_STATE_DRAG || holder == null) return
            list.dragging = true
            before = list.groups.map { it.id }
            (holder as Holder).lift(true)
        }

        override fun clearView(view: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(view, holder)
            (holder as Holder).lift(false)
            list.dragging = false
            if (list.groups.map { it.id } != before) list.store() else AppLists.refresh(distro)
        }
    }
}
