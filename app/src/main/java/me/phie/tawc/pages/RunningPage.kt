package me.phie.tawc.pages

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.OpenApp
import me.phie.tawc.launcher.OpenApps
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.session.DistroClose
import me.phie.tawc.session.SessionExit
import me.phie.tawc.session.SessionService
import me.phie.tawc.session.SessionWake
import me.phie.tawc.syncthing.Syncthing
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.emptyState
import me.phie.tawc.ui.group
import me.phie.tawc.ui.heading
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.paint
import me.phie.tawc.ui.progressBar
import me.phie.tawc.ui.row
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.show
import me.phie.tawc.ui.symbol
import me.phie.tawc.ui.symbolView

/** What a [Run] says about itself. */
internal fun Run.status(context: Context): String {
    code?.let { return context.getString(if (it == 0) R.string.run_done else R.string.run_failed_code) }
    val p = progress()
    return when {
        p.steps > 0 && p.at.isNotEmpty() -> context.getString(R.string.run_step_at, p.at, p.step, p.steps)
        p.steps > 0 -> context.getString(R.string.run_step, p.step, p.steps)
        else -> p.at
    }
}

/** Everything that runs, by distro: windows, installs, what has no window; and how to end it (notes/home.md). */
class RunningPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var scroll: PageColumn
    private val sum by lazy { context.note("").apply { setPadding(dp(4), 0, dp(4), dp(4)) } }
    private val body by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }

    private class Section(val head: LinearLayout, val name: TextView, val about: TextView, val awake: ImageButton, val exit: View, val rows: RowGroup)

    private val sections = HashMap<String, Section>()
    private val runRows = HashMap<Int, Pair<Row, LinearProgressIndicator>>()
    private var memory: Map<String, Long> = emptyMap()
    private var looking: Job? = null

    override fun create(): View {
        scroll = column()
        if (hasBack) scroll.add(topBar(str(R.string.place_running))) else scroll.add(context.heading(str(R.string.place_running)))
        scroll.add(sum)
        scroll.add(body)
        follow(Distros.all) { render() }
        follow(SessionService.running) { render() }
        follow(OpenApps.all) { render() }
        follow(Runs.all) { render() }
        follow(Syncthing.running) { render() }
        follow(SessionWake.held) { render() }
        follow(DistroClose.closing) { render() }
        follow(RemoteSession.state) { render() }
        return scroll
    }

    override fun onShow() {
        looking = scope.launch {
            launch {
                while (true) {
                    memory = withContext(Dispatchers.IO) { measure() }
                    render()
                    delay(MEMORY_MS)
                }
            }
            while (true) {
                showProgress()
                delay(PROGRESS_MS)
            }
        }
    }

    override fun onHide() {
        looking?.cancel()
    }

    /** By distro, shared memory included. */
    private fun measure(): Map<String, Long> = runCatching {
        val running = SessionService.running.value.keys
        val installs = Distros.now(context).filter { it.id in running }
        if (installs.isEmpty()) return emptyMap()
        ProcessScanner.scan(context, installs).processes.filter { it.ownerInstallId in running }.groupBy { it.ownerInstallId!! }
            .mapValues { (_, p) -> NativeBridge.nativeHeldMemory(p.map { it.pid }.toIntArray(), true) }
    }.getOrDefault(emptyMap())

    private fun size(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(context, bytes)

    private fun render() {
        if (!::scroll.isInitialized) return
        val running = SessionService.running.value
        val runs = Runs.all.value
        val shown = Distros.now(context).filter { it.id in running || runs.any { r -> r.installId == it.id } || Syncthing.isRunning(it.id) }
        val windows = OpenApps.all.value
        if (shown.isEmpty()) {
            sum.visibility = View.GONE
        } else {
            sum.visibility = View.VISIBLE
            val w = context.resources.getQuantityString(R.plurals.running_windows, windows.size, windows.size)
            val d = context.resources.getQuantityString(R.plurals.running_distros, shown.size, shown.size)
            val bytes = memory.filterKeys { k -> shown.any { it.id == k } }.values.sum()
            sum.text = if (bytes > 0) str(R.string.running_sum_memory, w, d, size(bytes)) else str(R.string.running_sum, w, d)
        }
        val views = ArrayList<View>()
        for (inst in shown) {
            val s = sections.getOrPut(inst.id) { section(inst) }
            s.name.text = DistroRegistry.displayLabel(inst)
            s.about.text = about(inst, running[inst.id])
            val awake = inst.id in SessionWake.held.value
            s.awake.isSelected = awake
            s.awake.setImageDrawable(context.symbol(R.drawable.sym_coffee, if (awake) context.look.accentText else context.look.ink))
            s.awake.background = if (awake) context.shape(context.look.accentSoft, 24f) else null
            s.exit.isEnabled = inst.id !in DistroClose.closing.value
            s.rows.set(rows(inst, windows.filter { it.installId == inst.id }, runs.filter { it.installId == inst.id }, running[inst.id]))
            views += s.head
            views += s.rows
        }
        sections.keys.retainAll(shown.mapTo(HashSet()) { it.id })
        runRows.keys.retainAll(runs.mapTo(HashSet()) { it.id })
        if (shown.isEmpty()) views += nothing
        views += processes
        if (views.size != body.childCount || views.indices.any { body.getChildAt(it) !== views[it] }) {
            body.removeAllViews()
            for (v in views) body.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private val nothing by lazy {
        context.emptyState(context.symbol(R.drawable.sym_layers), 48, 48, str(R.string.running_nothing), str(R.string.running_nothing_text))
    }
    private val processes by lazy {
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(24), 0, 0)
            addView(context.group(context.row(str(R.string.running_processes), str(R.string.running_processes_detail), R.drawable.sym_memory, go = true) {
                open(Route(Route.Kind.PROCESSES))
            }))
        }
    }

    private fun about(inst: Installation, running: SessionService.Companion.Running?): String {
        if (inst.id in DistroClose.closing.value) return str(R.string.distro_closing)
        val since = running?.let { DistroFacts.since(it.since) } ?: return str(R.string.distro_not_running)
        val bytes = memory[inst.id] ?: 0
        return if (bytes > 0) str(R.string.running_since_memory, since, size(bytes)) else str(R.string.running_since, since)
    }

    private fun section(inst: Installation): Section {
        val name = TextView(context).apply { look(17f, look.ink, 600) }
        val about = TextView(context).apply { look(13.5f, look.muted) }
        val label = DistroRegistry.displayLabel(inst)
        val awake = context.iconButton(R.drawable.sym_coffee, str(R.string.running_awake, label)) {
            SessionWake.set(inst.id, inst.id !in SessionWake.held.value)
        }
        val exit = context.button(str(R.string.running_exit), small = true) { exit(activity, inst.id) }
        val head = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(20), dp(4), dp(10))
            addView(context.doorView(inst))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(name)
                addView(about)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(12) })
            addView(awake, LinearLayout.LayoutParams(dp(48), dp(48)).also { it.marginEnd = dp(6) })
            addView(exit)
        }
        return Section(head, name, about, awake, exit, RowGroup(context))
    }

    private fun rows(inst: Installation, windows: List<OpenApp>, runs: List<Run>, running: SessionService.Companion.Running?): List<View> {
        val list = ArrayList<View>()
        for (run in runs) list += runRow(run).first
        val tiles = AppLists.of(inst.id).value
        for (w in windows) {
            val several = windows.count { it.entryId == w.entryId } > 1
            val state = w.state(context)
            val detail = if (several && w.title.isNotEmpty() && w.title != w.name) "${w.title}, ${state.replaceFirstChar { it.lowercase() }}" else state
            val icon = AppIcon(context, AppIcons.SMALL)
            val tile = tiles?.firstOrNull { it.id == w.entryId }
            if (tile != null) icon.show(tile) else icon.show(w.iconPath, w.terminal)
            list += context.row(w.name, detail) { OpenApps.toFront(context, w) }.leading(icon).oneLine()
                .trailing(context.iconButton(R.drawable.sym_close, str(R.string.running_close, w.name)) { OpenApps.close(context, w) }, 48).also(::tight)
        }
        if (Syncthing.isRunning(inst.id) && windows.none { it.entryId == LauncherEntry.Builtin.SYNCTHING.id }) {
            val name = str(R.string.builtin_syncthing)
            list += context.row(name, str(R.string.running_no_window)) {
                val entry = tiles?.firstOrNull { it.builtin == LauncherEntry.Builtin.SYNCTHING } ?: LauncherEntry.builtin(context, LauncherEntry.Builtin.SYNCTHING)
                me.phie.tawc.launcher.EntryLauncher.launch(context.applicationContext, inst, entry)
            }.leading(AppIcon(context, AppIcons.SMALL).show("", builtin = LauncherEntry.Builtin.SYNCTHING))
                .trailing(context.iconButton(R.drawable.sym_close, str(R.string.running_stop, name)) {
                    scope.launch(Dispatchers.IO) { Syncthing.stop(inst.id) }
                }, 48).also(::tight)
        }
        val remote = RemoteSession.state.value
        if (remote.running && remote.distroId == inst.id) {
            val n = running?.summary?.remoteClients ?: 0
            list += context.row(
                str(R.string.distro_remote),
                if (n > 0) context.resources.getQuantityString(R.plurals.session_remote_clients, n, n) else str(R.string.running_remote_none),
            ) { open(Route(Route.Kind.REMOTE, inst.id)) }.leading(tile(R.drawable.sym_lan))
                .trailing(context.iconButton(R.drawable.sym_close, str(R.string.running_stop, str(R.string.distro_remote))) { RemoteSession.stop() }, 48).also(::tight)
        }
        val left = (running?.summary?.strays ?: 0) + (running?.summary?.commands?.size ?: 0) - runs.count { it.isRunning }
        if (left > 0) {
            list += context.row(context.resources.getQuantityString(R.plurals.running_background, left, left), str(R.string.running_background_detail)) {
                open(Route(Route.Kind.PROCESSES, inst.id))
            }.leading(tile(R.drawable.sym_memory)).arrow()
        }
        return list
    }

    /** The button at the end brings its own room. */
    private fun tight(row: Row) = row.setPadding(row.paddingLeft, row.paddingTop, dp(4), row.paddingBottom)

    private fun dp(v: Int) = context.dp(v)

    /** A symbol as large as an app's icon. */
    private fun tile(icon: Int): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        background = context.shape(look.card2, 12f)
        minimumWidth = dp(40)
        minimumHeight = dp(40)
        addView(context.symbolView(icon, look.ink), LinearLayout.LayoutParams(dp(21), dp(21)))
    }

    // ---- installs and updates ----------------------------------------------

    private fun runRow(run: Run): Pair<Row, LinearProgressIndicator> {
        val old = runRows[run.id]
        if (old != null) return old.also { showProgress(run, it) }
        val bar = context.progressBar()
        val row = context.row(run.label, " ") { open(Route(Route.Kind.LOG, run.id.toString())) }.leading(
            tile(
                when (run.kind) {
                    Run.Kind.UPDATE -> R.drawable.sym_update
                    Run.Kind.REMOVE -> R.drawable.sym_delete
                    Run.Kind.INSTALL -> R.drawable.sym_download
                    Run.Kind.OTHER -> R.drawable.sym_terminal
                },
            ),
        ).below(bar)
        return (row to bar).also {
            runRows[run.id] = it
            showProgress(run, it)
        }
    }

    private fun showProgress() {
        for (run in Runs.all.value) runRows[run.id]?.let { showProgress(run, it) }
    }

    private fun showProgress(run: Run, views: Pair<Row, LinearProgressIndicator>) {
        val (row, bar) = views
        row.detail = run.status(context).ifEmpty { " " }
        val code = run.code
        row.detailColor = if (code != null && code != 0) context.look.bad else 0
        bar.visibility = if (run.isRunning) View.VISIBLE else View.GONE
        if (run.isRunning) bar.show(run.progress().percent ?: -1)
    }

    companion object {
        private const val PROGRESS_MS = 1000L
        private const val MEMORY_MS = 10_000L

        /** Asks when something of the user's runs, then ends all of [id]. */
        fun exit(activity: me.phie.tawc.TawcActivity, id: String) {
            val inst = Distros.get(id) ?: return
            val name = DistroRegistry.displayLabel(inst)
            val names = (OpenApps.all.value.filter { it.installId == id && !it.ended }.map { it.name } +
                Runs.all.value.filter { it.installId == id && it.isRunning }.map { it.label } +
                listOfNotNull(activity.getString(R.string.builtin_syncthing).takeIf { Syncthing.isRunning(id) })).distinct()
            val go = { SessionExit.exit(activity.applicationContext, id) }
            if (names.isEmpty()) return go()
            activity.ask(
                activity.getString(R.string.running_exit_title, name), activity.getString(R.string.running_exit_text, names.joinToString(", ")),
                activity.getString(R.string.running_exit), danger = true, yes = go,
            )
        }
    }
}

/** An install, update or removal: what it prints, and a keyboard for its questions. */
class LogPage(host: PageHost, route: Route) : Page(host, route) {
    private val run: Run? = Runs.get(route.a.toIntOrNull() ?: 0)
    private var pane: me.phie.tawc.terminal.TerminalPane? = null
    private val bar by lazy { topBar(run?.label.orEmpty()) }
    private val progress by lazy { context.progressBar() }
    private val button by lazy { context.button(str(R.string.run_stop)) { pressed() } }
    private var looking: Job? = null

    override fun create(): View {
        val run = run
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        if (run == null) {
            root.addView(bar)
            root.post { host.drop(route) }
            return root
        }
        val inst = Distros.now(context).firstOrNull { it.id == run.installId }
        bar.sub = inst?.let { str(R.string.run_in_distro_line, DistroRegistry.displayLabel(it)) }
        bar.action(button)
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.setMargins(dp(if (hasBack) 10 else 16), dp(6), dp(16), dp(6)) })
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.setMargins(dp(16), 0, dp(16), dp(8)) })
        val method = inst?.let { me.phie.tawc.install.InstallationMethod.forKey(context, it.method) as? me.phie.tawc.install.TawcrootMethod }
        if (method != null) {
            val p = me.phie.tawc.terminal.TerminalPane(activity, run.installId, method, object : me.phie.tawc.terminal.TerminalPane.Host {
                override fun onSessionExited(session: com.termux.terminal.TerminalSession) {
                    Runs.ended(session)
                    update()
                }

                override fun onInput(session: com.termux.terminal.TerminalSession) = Runs.output(session)

                override fun onEnterAfterExit(session: com.termux.terminal.TerminalSession) = host.back()

                override fun onOutput(session: com.termux.terminal.TerminalSession) = Runs.output(session)
            }, afterwards = { Runs.Client(run.installId) })
            pane = p
            root.addView(p.view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            // One that ended has nobody to write to any more.
            if (run.isRunning) p.adopt(listOf(run.session))
            p.keysBar = run.isRunning
            p.show(run.session, keyboard = false)
        }
        update()
        return root
    }

    private fun dp(v: Int) = context.dp(v)

    private fun update() {
        val run = run ?: return
        val done = run.code
        bar.title = run.label
        progress.visibility = if (done == null) View.VISIBLE else View.GONE
        if (done == null) progress.show(run.progress().percent ?: -1)
        if (done != null) pane?.keysBar = false
        if (done != null) bar.sub = str(if (done == 0) R.string.run_state_done else R.string.run_state_failed)
        button.text = str(if (done == null) R.string.run_stop else R.string.run_done)
        button.paint(if (done == null) ButtonKind.PLAIN else ButtonKind.MAIN)
    }

    override fun onShow() {
        looking = scope.launch {
            while (run?.isRunning == true) {
                update()
                delay(1000)
            }
            update()
        }
    }

    override fun onHide() {
        looking?.cancel()
        // It was looked at.
        if (run?.isRunning == false) Runs.forget(run)
    }

    private fun pressed() {
        val run = run ?: return
        if (!run.isRunning) return host.back()
        activity.ask(str(R.string.run_stop_title), str(R.string.run_stop_text), str(R.string.run_stop), danger = true, no = str(R.string.run_go_on)) {
            if (run.isRunning) me.phie.tawc.terminal.TerminalSessions.hangUp(listOf(run.session))
        }
    }

    override fun onDestroy() {
        pane?.detach()
    }
}
