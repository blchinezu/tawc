package me.phie.tawc.pages

import android.content.Context
import android.view.View
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.phie.tawc.KeyboardAndMouse
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.levels.Chain
import me.phie.tawc.levels.Layer
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.Levels
import me.phie.tawc.levels.RunLine
import me.phie.tawc.levels.RunPage
import me.phie.tawc.levels.TileKind
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.group
import me.phie.tawc.ui.heading
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle

/** Counts whatever a level's settings can change by. */
internal fun levelChanges(): Flow<Unit> =
    combine(Levels.changed, LauncherStore.writes, WindowScale.changes, KeyboardAndMouse.connected) { _, _, _, _ -> }

/** The rows of settings at one level: their values, and whose they are. */
class RunRows(private val context: Context, private val level: Level) {
    private val texts = RunTexts(context)
    private val rows = HashMap<RunLine, Row>()

    fun works(line: RunLine) = texts.works(line)

    fun row(line: RunLine): Row = rows.getOrPut(line) {
        context.row(context.getString(line.main.title)) { RunSheet.open(context, level, line) }
    }

    fun show(chain: Chain, below: List<Layer>) {
        for ((line, row) in rows) {
            row.value = texts.value(line.main, chain)
            row.own = level != Level.Everywhere && line.isOwn(chain)
            row.detail = texts.detail(line, chain, below)
        }
    }
}

/** One of the three pages about how apps run, the same for everywhere, a distro and an app (notes/levels.md). */
class RunSettingsPage(host: PageHost, route: Route) : Page(host, route) {
    private val level = route.level
    private val page = RunPage.of(route.c)
    private val rows = RunRows(host.activity, level)
    private val texts = RunTexts(host.activity)
    private var shownKind: TileKind? = null
    private var built = false
    private lateinit var scroll: PageColumn
    private var opacity: Row? = null

    override fun create(): View {
        scroll = column()
        scope.launch {
            levelChanges().collectLatest {
                val chain = Levels.load(context, level) ?: return@collectLatest host.drop(route)
                val below = Levels.below(context, level) { !it.locked || DistroLock.isUnlocked(it.id) }
                if (!built || chain.kind != shownKind) build(chain)
                rows.show(chain, below)
            }
        }
        return scroll
    }

    private fun build(chain: Chain) {
        built = true
        shownKind = chain.kind
        val column = scroll.column
        column.removeAllViews()
        val name = str(texts.pageName(page))
        if (hasBack) scroll.add(topBar(name, where(chain))) else scroll.add(context.heading(name))
        scroll.add(context.subtitle(intro(chain)))
        val lines = RunLine.on(page, chain.kind).filter(rows::works)
        for ((section, of) in lines.groupBy { it.main.section }) {
            scroll.add(context.label(str(section)))
            val group = RowGroup(context).add(*of.map(rows::row).toTypedArray())
            if (level == Level.Everywhere && section == R.string.run_section_keyboard) group.add(opacityRow())
            scroll.add(group)
        }
        if (page == RunPage.POWER) scroll.add(context.subtitle(str(if (chain.kind == TileKind.TERMINAL) R.string.battery_terminal_detail else R.string.battery_left_alone)), 16)
    }

    private fun where(chain: Chain): String = when (level) {
        Level.Everywhere -> str(R.string.run_everywhere)
        is Level.Distro -> chain.own.name
        is Level.Tile -> str(R.string.run_in, chain.own.name, chain.layers.first { it.what == Layer.What.DISTRO }.name)
    }

    private fun intro(chain: Chain): String {
        val name = chain.own.name
        if (level == Level.Everywhere) return str(R.string.run_intro_everywhere)
        val above = texts.nameOf(chain.layers.dropLast(1).last { it.level != null })
        return when {
            level is Level.Distro -> str(R.string.run_intro_distro, name)
            chain.isBrowser -> str(R.string.run_intro_browser, name, above)
            (level as Level.Tile).entry == me.phie.tawc.launcher.LauncherEntry.Builtin.TERM.id -> str(R.string.run_intro_terminal, above)
            else -> str(R.string.run_intro_tile, name, above)
        }
    }

    /** Only for all of TAWC: it is one button. */
    private fun opacityRow(): Row = context.row(str(R.string.run_keyboard_opacity), value = str(R.string.run_percent, Settings.keyboardButtonOpacity)) {
        val sheet = Sheet(context, str(R.string.run_keyboard_opacity), str(R.string.run_keyboard_button))
        sheet.add(context.group(sliderRow(context, (Settings.MIN_KEYBOARD_BUTTON_OPACITY..100 step 10).toList(), Settings.keyboardButtonOpacity, { str(R.string.run_percent, it) }) {
            Settings.keyboardButtonOpacity = it
            opacity?.value = str(R.string.run_percent, it)
        }), 12)
        sheet.show()
    }.also { opacity = it }
}

/** The three pages as rows, for the page of [level]. */
class RunPageRows(private val page: Page, private val context: Context, private val level: Level, private val open: (Route) -> Unit) {
    private val texts = RunTexts(context)
    private val rows = RunPage.entries.associateWith { p ->
        val icon = when (p) {
            RunPage.DISPLAY -> R.drawable.sym_aspect_ratio
            RunPage.INPUT -> R.drawable.sym_keyboard
            RunPage.POWER -> R.drawable.sym_battery_saver
        }
        context.row(context.getString(texts.pageName(p)), if (level == Level.Everywhere) context.getString(about(p)) else " ", icon, go = true) { open(Route.run(level, p)) }
    }
    val group: RowGroup = context.group(*rows.values.toTypedArray())

    private fun about(p: RunPage) = when (p) {
        RunPage.DISPLAY -> R.string.run_page_display_detail
        RunPage.INPUT -> R.string.run_page_input_detail
        RunPage.POWER -> R.string.run_page_power_detail
    }

    /** Marks the one whose page is shown beside. */
    fun choose(route: Route?) = rows.forEach { (p, row) -> row.chosen = route == Route.run(level, p) }

    fun show(chain: Chain) {
        if (level == Level.Everywhere) return
        for ((p, row) in rows) {
            val lines = RunLine.on(p, chain.kind).filter(texts::works)
            row.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
            val own = lines.filter { it.isOwn(chain) }
            row.own = own.isNotEmpty()
            row.detail = if (own.isNotEmpty()) context.getString(R.string.run_set_here_which, own.joinToString(", ") { context.getString(it.main.title) })
            else texts.sameAs(chain.layers.dropLast(1).lastOrNull { it.level != null })
        }
    }
}
