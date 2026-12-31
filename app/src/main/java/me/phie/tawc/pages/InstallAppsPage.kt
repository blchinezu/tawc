package me.phie.tawc.pages

import android.graphics.BitmapFactory
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.IconShape
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.Chip
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.SearchField
import me.phie.tawc.ui.Strip
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.checkRow
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.symbolView

/**
 * The programs TAWC can install by itself, to be ticked (notes/app-installer.md).
 * What a ticked one needs is ticked with it. Installing goes on in a [Run].
 */
class InstallAppsPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private val welcome = route.b == WELCOME
    private val actions = TileActions(activity, scope, {}, null) { open(Route(Route.Kind.LOG, it.toString())) }
    private lateinit var inst: Installation
    private lateinit var family: String
    private lateinit var scroll: PageColumn
    private val chips by lazy { Strip(context, 6, 16) }
    private val list by lazy { RowGroup(context) }
    private val empty by lazy { context.note("").apply { setPadding(dp(6), dp(18), dp(6), dp(18)) } }
    private lateinit var search: SearchField
    private lateinit var install: MaterialButton

    /** What can be ticked, and the rest of the catalog that is here already. */
    private var offered: List<CatalogApp> = emptyList()
    private var there: List<CatalogApp> = emptyList()
    private val rows = HashMap<String, Row>()
    private var category = ""
    private val ticked: LinkedHashSet<String> = picked.getOrPut(distro) { LinkedHashSet() }

    override fun create(): View {
        scroll = column()
        val found = InstallationStore(context).load(distro)
        val fam = found?.let { DistroRegistry.forInstallation(it)?.appFamily }
        if (found == null || fam == null || found.state != Installation.State.READY) return scroll.also { it.post { host.drop(route) } }
        inst = found
        family = fam
        if (route.b.isNotEmpty() && !welcome) ticked += route.b
        val name = DistroRegistry.displayLabel(inst)
        scroll.add(topBar(str(if (welcome) R.string.catalog_welcome else R.string.distro_install), str(R.string.catalog_in, name)))
        search = SearchField(context, str(R.string.catalog_search)) { show() }
        scroll.add(search, 6)
        scroll.column.addView(chips, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also {
            it.setMargins(-context.dp(16), context.dp(8), -context.dp(16), context.dp(8))
        })
        scroll.add(list)
        scroll.add(empty)
        empty.text = str(R.string.install_apps_loading)
        install = context.button(str(R.string.install_apps_install), ButtonKind.MAIN) { install() }.apply { isEnabled = false }
        // An install or update that ended may have changed what is here.
        follow(Runs.all.map { Runs.running(distro)?.id }.distinctUntilChanged()) { load() }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(object : LinearLayout(context) {
                // As wide as the list above.
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                    super.onMeasure(scroll.widthFor(widthMeasureSpec), heightMeasureSpec)
            }.apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(scroll.column.paddingLeft, dp(10), scroll.column.paddingRight, dp(12))
                if (welcome) {
                    addView(
                        context.button(str(R.string.install_apps_skip), ButtonKind.TEXT) { host.back() },
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = dp(8) },
                    )
                }
                addView(install, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private suspend fun load() {
        val rootfs = InstallationStore(context).rootfsDir(distro)
        val (here, not) = withContext(Dispatchers.IO) {
            AppCatalog.load(context).filter { it.supports(family, inst.distro) }.partition { it.isInstalledIn(rootfs, family) }
        }
        there = here
        offered = not
        ticked.retainAll(not.map { it.id }.toSet())
        rows.clear()
        for (app in not) rows[app.id] = offer(app)
        for (app in here) rows[app.id] = installed(app)
        val categories = (not + here).map { it.category }.distinct()
        chips.set((listOf("") + categories).map { c ->
            Chip(context, str(if (c.isEmpty()) R.string.catalog_all else name(c))).apply {
                on = c == category
                setOnClickListener {
                    category = c
                    for (i in 0 until chips.line.childCount) (chips.line.getChildAt(i) as Chip).let { it.on = it === this }
                    show()
                }
            }
        })
        show()
        count()
    }

    private fun icon(app: CatalogApp) = ImageView(context).apply {
        val size = dp(40)
        runCatching {
            context.assets.open("${AppCatalog.ASSET_DIR}/${app.id}/icon.png").use { setImageBitmap(IconShape.round(BitmapFactory.decodeStream(it), size)) }
        }.onFailure { setImageResource(R.drawable.ic_app_fallback) }
    }

    /** What it is, and how large. */
    private fun about(app: CatalogApp): String =
        listOfNotNull(app.description.takeIf { it.isNotBlank() }, app.size[family]?.takeIf { it > 0 }?.let(::size)).joinToString(", ")

    private fun offer(app: CatalogApp): Row = context.checkRow(title(app), about(app), app.id in ticked) { on ->
        if (on) ticked += app.id else ticked -= app.id
        count()
    }.leading(icon(app), 40)

    private fun installed(app: CatalogApp): Row = context.row(title(app), str(R.string.catalog_installed)) { remove(app) }
        .leading(icon(app), 40).trailing(context.symbolView(R.drawable.sym_check, context.look.ok), 24)

    private fun title(app: CatalogApp): CharSequence = if (app.tag == null) app.name else "${app.name} (${app.tag})"

    private fun remove(app: CatalogApp) {
        scope.launch {
            val command = withContext(Dispatchers.IO) { actions.uninstallOf(inst, app.id) } ?: return@launch
            context.ask(str(R.string.catalog_remove_title, app.name), str(R.string.catalog_remove_text), str(R.string.catalog_remove), danger = true) {
                actions.uninstall(distro, app.name, command) {}
            }
        }
    }

    private fun show() {
        val q = search.text.trim()
        fun fits(app: CatalogApp) = (category.isEmpty() || app.category == category) &&
            (q.isEmpty() || SearchWords.matches(q, "${app.name} ${app.id} ${app.description} ${str(name(app.category))}"))
        val shown = (offered + there).filter(::fits)
        list.set(shown.mapNotNull { rows[it.id] })
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        empty.text = if (q.isEmpty()) str(R.string.install_apps_all_installed) else str(R.string.search_none, q)
    }

    /** Set while [count] ticks rows itself. */
    private var counting = false

    /** Ticks what the ticked ones need, and says how much it all is. */
    private fun count() {
        if (counting) return
        counting = true
        val pulled = AppCatalog.pulledIn(offered, ticked, emptySet())
        for (app in offered) {
            val row = rows[app.id] ?: continue
            val by = pulled[app.id]
            if (by != null) {
                // Comes along; it can't be left out until what needs it is.
                ticked -= app.id
                row.isEnabled = false
                row.checked = true
                row.detail = str(R.string.install_apps_needed_by, by.joinToString(", "))
            } else if (!row.isEnabled) {
                row.isEnabled = true
                row.checked = app.id in ticked
                row.detail = about(app)
            }
        }
        counting = false
        val ids = AppCatalog.installOrder(offered, ticked)
        val mb = ids.sumOf { id -> offered.firstOrNull { it.id == id }?.size?.get(family) ?: 0 }
        install.isEnabled = ids.isNotEmpty() && Runs.running(distro) == null
        install.text = when {
            Runs.running(distro) != null -> str(R.string.catalog_wait)
            ids.isEmpty() -> str(R.string.install_apps_install)
            mb > 0 -> str(R.string.install_apps_install_count_size, ids.size, size(mb))
            else -> str(R.string.install_apps_install_count, ids.size)
        }
    }

    private fun install() {
        val ids = AppCatalog.installOrder(offered, ticked)
        if (ids.isEmpty()) return
        install.isEnabled = false
        val names = ids.map { id -> offered.first { it.id == id }.name }
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { AppCatalog.syncGuestFiles(context.applicationContext) }.isSuccess }
            if (!ok) {
                Toast.makeText(context, R.string.install_apps_failed_prepare, Toast.LENGTH_LONG).show()
                return@launch count()
            }
            val label = if (names.size == 1) str(R.string.run_installing, names[0]) else context.resources.getQuantityString(R.plurals.run_installing_many, names.size, names.size)
            val run = Runs.start(activity, distro, Run.Kind.INSTALL, label, AppCatalog.command(family, ids)) ?: return@launch count()
            ticked.clear()
            // Back from the log leads to Running, or here again, not to an old list.
            host.drop(route)
            host.open(Route(Route.Kind.LOG, run.id.toString()), null)
        }
    }

    private fun name(category: String): Int = when (category) {
        "browsers" -> R.string.install_apps_cat_browsers
        "office" -> R.string.install_apps_cat_office
        "media" -> R.string.install_apps_cat_media
        "internet" -> R.string.install_apps_cat_internet
        "fonts" -> R.string.install_apps_cat_fonts
        else -> R.string.install_apps_cat_utilities
    }

    private fun size(mb: Int): String = if (mb >= 1000) str(R.string.install_apps_size_gb, mb / 1000.0) else str(R.string.install_apps_size_mb, mb)

    companion object {
        /** Shown by itself, once, after a new distro was installed. */
        const val WELCOME = "*"

        /** What is ticked per distro, kept while TAWC runs: the page is made again when the window changes. */
        private val picked = HashMap<String, LinkedHashSet<String>>()
    }
}
