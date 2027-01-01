package me.phie.tawc.pages

import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.FolderTree
import me.phie.tawc.folders.Folders
import me.phie.tawc.folders.RemoteFolder
import me.phie.tawc.install.BindShadow
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.WhenClosed
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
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
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow

/** Folders of other machines in a distro (notes/remote-folders.md). */
class FoldersPage(host: PageHost, route: Route) : Page(host, route) {
    private val id = route.a
    private val store = InstallationStore(host.activity)
    private val folders = FolderStore(store)
    private lateinit var scroll: PageColumn
    private val list by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }
    private val closed by lazy { WhenClosed(activity, scope, id, R.string.close_distro_folders) { host.drop(route) } }

    private var all = emptyList<RemoteFolder>()
    private var tiles = emptyMap<String, EntryFields>()
    private var unsent = emptyMap<String, FolderTree.Unsent>()
    private var looking: Job? = null
    private var shown: Any? = null

    override fun create(): View {
        scroll = column()
        val inst = store.load(id) ?: return scroll.also { it.post { host.drop(route) } }
        scroll.add(topBar(str(R.string.title_folders), DistroRegistry.displayLabel(inst)))
        scroll.add(context.subtitle(str(R.string.folders_intro)))
        scroll.add(list)
        follow(FolderStore.changed) { look() }
        follow(Folders.states) { look() }
        follow(LauncherStore.writes) { look() }
        return scroll
    }

    override fun onShow() = look()

    override fun onHide() {
        looking?.cancel()
    }

    /** Reads what there is and shows it, again and again while files are on their way. */
    private fun look() {
        if (!isShown) return
        looking?.cancel()
        looking = scope.launch {
            while (true) {
                withContext(Dispatchers.IO) {
                    val now = folders.load(id).sortedWith(RemoteFolder.BY_NAME)
                    val ssh = LauncherStore(context.applicationContext).load(id)?.shortcuts.orEmpty().filterValues { it.ssh != null }
                    val left = now.associate { it.id to Folders.unsent(id, it.id) }.filterValues { it.files > 0 }
                    Triple(now, ssh, left)
                }.let { (now, ssh, left) ->
                    all = now
                    tiles = ssh
                    unsent = left
                }
                // New rows would swallow a tap.
                val news = listOf(all, tiles, unsent, all.map { Folders.stateOf(id, it.id) })
                if (news != shown) render()
                shown = news
                if (unsent.isEmpty()) break
                delay(WATCH_MS)
            }
        }
    }

    private fun render() {
        list.removeAllViews()
        fun add(v: View, top: Int = 10) = list.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also { it.topMargin = context.dp(top) })
        if (tiles.isEmpty() && all.isEmpty()) {
            add(context.note(str(R.string.folders_needs_tile)).apply { setPadding(dp(6), dp(6), dp(6), dp(6)) })
            add(context.button(str(R.string.folders_new_tile), ButtonKind.MAIN, R.drawable.sym_add) { newTile() })
            return
        }
        if (all.isNotEmpty()) add(context.group(*all.map(::row).toTypedArray()))
        if (all.size < RemoteFolder.MAX) {
            add(context.button(str(R.string.folders_add), ButtonKind.MAIN, R.drawable.sym_add) {
                // It is mounted with a fingerprint or what stands in for it.
                DistroLock.prepare(activity) { ok -> if (ok) edit(null) }
            }, 14)
        }
    }

    private fun newTile() = open(Route(Route.Kind.APP, id, "", NewTile.SSH.name))

    private fun nameOf(tile: String): String? = tiles[tile]?.let { it.name ?: tile }

    private fun row(f: RemoteFolder): Row {
        val state = Folders.stateOf(id, f.id)
        val where = nameOf(f.tile)?.let { "$it: ${f.path.ifEmpty { "~" }}" } ?: str(R.string.folders_tile_gone)
        val now = when (state.phase) {
            Folders.Phase.OFF -> if (f.always) str(R.string.folders_state_always) else null
            Folders.Phase.MOUNTING -> str(R.string.folders_state_mounting)
            Folders.Phase.MOUNTED -> str(R.string.folders_state_mounted)
            Folders.Phase.EJECTING -> str(R.string.folders_state_ejecting)
        }
        val row = context.row(f.name, listOfNotNull(where, now).joinToString("\n"), R.drawable.sym_dns) { edit(f) }
        fun say(text: String, color: Int) = row.below(context.note(text, color, 13.5f), 3)
        state.error?.let { say(it, context.look.bad) }
        unsent[f.id]?.let { u ->
            say(
                when {
                    u.failed > 0 -> plural(R.plurals.folders_failed_files, u.failed, str(Folders.why(u.errno)))
                    state.phase == Folders.Phase.OFF -> plural(R.plurals.folders_unsent_later, u.files)
                    else -> plural(R.plurals.folders_unsent_now, u.files)
                },
                context.look.warn,
            )
            if (u.failed > 0) {
                row.below(context.button(str(R.string.folders_again), ButtonKind.PLAIN, small = true) { Folders.retry(id, f.id) }, 8)
            }
        }
        when (state.phase) {
            Folders.Phase.OFF -> if (f.tile in tiles) row.trailing(context.iconButton(R.drawable.sym_play_arrow, str(R.string.folders_mount, f.name), context.look.accentText) { mount(f) }, 48)
            Folders.Phase.MOUNTED -> row.trailing(context.iconButton(R.drawable.sym_eject, str(R.string.folders_eject, f.name), context.look.accentText) { eject(f) }, 48)
            else -> {}
        }
        return row
    }

    private fun plural(id: Int, n: Int, vararg more: Any) = context.resources.getQuantityString(id, n, n, *more)

    // ---- mounting --------------------------------------------------------------

    /** Its error is shown in its row. */
    private fun mount(f: RemoteFolder) = Folders.mountAsking(activity, id, f) {}

    private fun eject(f: RemoteFolder) {
        val app = context.applicationContext
        Folders.eject(id, f.id) { r ->
            val text = Folders.textOf(app, id, f.id, r) ?: return@eject
            scope.launch { if (isShown) Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
        }
    }

    // ---- changing ----------------------------------------------------------------

    private fun edit(old: RemoteFolder?) {
        fun path(value: String, hint: String): EditText = context.input(value, hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            typeface = Typeface.MONOSPACE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val sheet = Sheet(context, str(if (old == null) R.string.folders_add else R.string.folders_edit), old?.name)
        var tile = old?.tile?.takeIf { it in tiles } ?: tiles.keys.singleOrNull().orEmpty().takeIf { old == null }.orEmpty()
        var readOnly = old?.readOnly == true
        var always = old?.always == true
        val there = path(old?.path.orEmpty(), str(R.string.folders_path_hint))
        val here = path(old?.at?.let(RemoteFolder::shown).orEmpty(), "")
        fun suggested() = "~/" + (RemoteFolder.cleanPath(there.text.toString()).trimEnd('/').substringAfterLast('/').ifEmpty { nameOf(tile)?.replace('/', ' ') } ?: "Remote")
        fun hint() {
            here.hint = suggested()
        }
        lateinit var machine: Row
        fun showTile() {
            machine.detail = nameOf(tile) ?: str(R.string.folders_tile_pick)
            hint()
        }
        machine = context.row(str(R.string.folders_tile), icon = R.drawable.sym_dns, go = true) {
            val ids = tiles.keys.sortedBy { nameOf(it)?.lowercase() }
            val options = ids.map { (nameOf(it) ?: it) to tiles[it]?.ssh?.direct?.command } + (str(R.string.folders_new_tile) to str(R.string.folders_new_tile_detail))
            context.pick(str(R.string.folders_tile), null, options, ids.indexOf(tile)) { i ->
                if (i < ids.size) {
                    tile = ids[i]
                    showTile()
                } else {
                    sheet.close()
                    newTile()
                }
            }
        }
        showTile()
        there.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = hint()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        val wrong = context.note("", context.look.bad, 13.5f).apply {
            setPadding(dp(6), dp(10), dp(6), 0)
            visibility = View.GONE
        }
        fun say(text: String) {
            wrong.text = text
            wrong.visibility = View.VISIBLE
        }
        sheet.add(context.group(machine), 10)
        sheet.add(context.label(str(R.string.folders_path))).add(there)
        sheet.add(context.label(str(R.string.folders_at))).add(here)
        sheet.add(
            context.group(
                context.switchRow(str(R.string.folders_always), str(R.string.folders_always_detail), on = always) { always = it },
                context.switchRow(str(R.string.manage_binds_read_only), str(R.string.folders_read_only_detail), on = readOnly) { readOnly = it },
            ),
            14,
        )
        sheet.add(wrong)
        sheet.add(context.button(str(R.string.action_save), ButtonKind.MAIN) {
            val at = RemoteFolder.cleanPlace(here.text.toString().ifBlank { suggested() })
            val new = RemoteFolder(old?.id ?: RemoteFolder.newId(), tile, RemoteFolder.cleanPath(there.text.toString()), at, readOnly, always)
            save(old, new, ::say) { sheet.close() }
        }, 18)
        if (old != null) {
            sheet.add(context.button(str(R.string.action_remove), ButtonKind.DANGER) {
                sheet.close()
                remove(old)
            }, 8)
        }
        sheet.show()
    }

    /** [say] gets what is wrong; [done] runs once it is saved. */
    private fun save(old: RemoteFolder?, new: RemoteFolder, say: (String) -> Unit, done: () -> Unit) {
        if (new == old) return done()
        if (new.tile !in tiles) return say(str(R.string.folders_tile_pick))
        if (!RemoteFolder.isPlace(new.at)) return say(str(R.string.folders_bad_place))
        scope.launch {
            val inst = withContext(Dispatchers.IO) { store.load(id) } ?: return@launch
            RemoteFolder.inTheWay(new.at, all.filter { it.id != new.id }, inst.externalBinds)?.let {
                return@launch say(str(R.string.folders_in_the_way, RemoteFolder.shown(it)))
            }
            if (new.sameBind(old)) {
                // Files that wait for the old place: the next mount asks.
                store(old, new)
                return@launch done()
            }
            val hides = if (new.at == old?.at) null else withContext(Dispatchers.IO) { BindShadow.below(store.rootfsDir(id), new.at, inst.externalBinds) }?.takeIf { it.files > 0 }
            fun go() = closed.run {
                store(old, new)
                done()
            }
            if (hides == null) return@launch go()
            context.ask(
                str(R.string.manage_binds_hide_title),
                plural(R.plurals.folders_will_hide, hides.files.toInt(), RemoteFolder.shown(new.at), android.text.format.Formatter.formatFileSize(context, hides.bytes)),
                str(R.string.manage_binds_hide_go), danger = true,
            ) { go() }
        }
    }

    private fun store(old: RemoteFolder?, new: RemoteFolder) = folders.update(id) { now ->
        if (old == null) now + new else now.map { if (it.id == new.id) new else it }
    }

    private fun remove(f: RemoteFolder) {
        val left = unsent[f.id]?.files ?: 0
        val text = str(R.string.folders_remove_text) + if (left > 0) "\n\n" + plural(R.plurals.folders_remove_unsent, left, RemoteFolder.shown(f.at)) else ""
        context.ask(str(R.string.folders_remove_title, f.name), text, str(R.string.action_remove), danger = true) {
            closed.run {
                val n = withContext(Dispatchers.IO) {
                    folders.update(id) { now -> now.filter { it.id != f.id } }
                    Folders.removed(id, f)
                }
                if (n > 0) Toast.makeText(context.applicationContext, plural(R.plurals.folders_kept, n, RemoteFolder.shown(f.at)), Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        private const val WATCH_MS = 2_000L

        /** For the row that leads here. */
        fun summary(page: android.content.Context, inst: Installation): String {
            val all = FolderStore(page).load(inst.id).sortedWith(RemoteFolder.BY_NAME)
            if (all.isEmpty()) return page.getString(R.string.distro_networks_none)
            val mounted = all.count { Folders.stateOf(inst.id, it.id).phase == Folders.Phase.MOUNTED }
            val names = all.joinToString(", ") { it.name }
            return if (mounted == 0) names else page.getString(R.string.folders_summary_mounted, names, mounted)
        }
    }
}
