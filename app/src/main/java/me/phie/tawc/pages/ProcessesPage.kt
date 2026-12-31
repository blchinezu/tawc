package me.phie.tawc.pages

import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.phie.tawc.R
import me.phie.tawc.install.ChrootMethod
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.tasks.ListEdit
import me.phie.tawc.tasks.ProcessInfo
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.tasks.TaskGroup
import me.phie.tawc.tasks.TaskMarks
import me.phie.tawc.tasks.TaskRow
import me.phie.tawc.tasks.listEdits
import me.phie.tawc.tasks.taskGroups
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.row
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.switchRow

/**
 * What runs in each distro, as a tree, with a button to stop each. Looked at
 * again every two seconds while it is on the screen; only rows that look
 * different are replaced, so one under a finger stays (notes/session-service.md).
 */
class ProcessesPage(host: PageHost, route: Route) : Page(host, route) {
    private val store = InstallationStore(host.activity)

    /** The distro it was opened for; empty: all. */
    private val only = route.a
    private var showAll = only.isEmpty()
    private lateinit var scroll: PageColumn
    private val list by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }
    private val empty by lazy { context.note(str(R.string.task_manager_empty)).apply { setPadding(dp(6), dp(18), dp(6), 0) } }

    private var looking: Job? = null
    private var scan: Job? = null
    private val stopping = HashSet<Int>()
    private val stoppingDistros = HashSet<String>()
    private val collapsed = HashSet<Int>()
    private var installs: List<Installation> = emptyList()
    private var result = ProcessScanner.ScanResult(emptyList())
    private val cards = ArrayList<Card>()

    /** The process whose details are open, and their stop button. */
    private var details: Pair<Int, MaterialButton>? = null

    override fun create(): View {
        scroll = column()
        val inst = Distros.now(context).firstOrNull { it.id == only }
        scroll.add(topBar(str(R.string.running_processes), inst?.let { DistroRegistry.displayLabel(it) }))
        if (inst != null) {
            scroll.add(context.group(context.switchRow(str(R.string.task_manager_all_distros), on = false) {
                showAll = it
                render()
            }), 10)
        }
        empty.visibility = View.GONE
        scroll.add(list)
        scroll.add(empty)
        return scroll
    }

    override fun onShow() {
        looking = scope.launch {
            while (isActive) {
                refresh()
                delay(EVERY_MS)
            }
        }
    }

    override fun onHide() {
        looking?.cancel()
        scan?.cancel()
    }

    /** Nothing while the last look isn't done: the next one comes. */
    private fun refresh() {
        if (scan?.isActive == true) return
        scan = scope.launch {
            val (all, found) = runInterruptible(Dispatchers.IO) { store.list().let { it to ProcessScanner.scan(context, it) } }
            installs = all
            result = found
            render()
        }
    }

    private fun marks() = TaskMarks(collapsed, stopping, stoppingDistros)

    private fun process(pid: Int): ProcessInfo? = result.processes.firstOrNull { it.pid == pid }

    private fun render() {
        collapsed.retainAll(result.processes.mapTo(HashSet()) { it.pid })
        details?.let { (pid, button) -> button.isEnabled = process(pid)?.let { !marks().isStopping(it) } == true }
        val groups = taskGroups(installs, result, only.takeUnless { showAll }, marks(), { DistroRegistry.displayLabel(it) }) {
            str(R.string.task_manager_uninstalled_group, it)
        }
        empty.visibility = if (groups.isEmpty() && installs.isNotEmpty()) View.VISIBLE else View.GONE
        val old = cards.associateBy { it.group.key }
        for (edit in listEdits(cards.map { it.group.key }, groups.map { it.key })) when (edit) {
            is ListEdit.Remove -> {
                list.removeViewAt(edit.at)
                cards.removeAt(edit.at)
            }
            is ListEdit.Insert -> {
                val group = groups[edit.item]
                val card = old[group.key] ?: Card(group)
                list.addView(card.view, edit.at, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                cards.add(edit.at, card)
            }
        }
        for ((card, group) in cards.zip(groups)) card.show(group)
    }

    /** One distro's, or what an uninstalled one left. */
    private inner class Card(var group: TaskGroup) {
        val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val rows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.shape(look.card, 26f, 26f, look.edge)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        init {
            for (row in group.rows) rows.addView(view(row))
            view.addView(head())
            view.addView(rows, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        private fun head(): View {
            val id = group.installId
            val stop = if (id == null) null else if (group.stopping) str(R.string.action_stopping) else str(R.string.action_stop_all)
            return context.label(group.title, stop) { if (id != null && !group.stopping) stopAll(id) }
        }

        fun show(new: TaskGroup) {
            if (new == group) return
            val old = group
            group = new
            if (new.title != old.title || new.stopping != old.stopping) {
                view.removeViewAt(0)
                view.addView(head(), 0)
            }
            for (edit in listEdits(old.rows, new.rows)) when (edit) {
                is ListEdit.Remove -> rows.removeViewAt(edit.at)
                is ListEdit.Insert -> rows.addView(view(new.rows[edit.item]), edit.at)
            }
        }
    }

    private fun view(row: TaskRow): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        background = context.pressable(0, 18f)
        setPadding(dp(4 + 16 * minOf(row.depth, DEEPEST)), 0, 0, 0)
        setOnClickListener { process(row.pid)?.let(::showDetails) }
        val fold = if (row.hasChildren) {
            context.iconButton(if (row.collapsed) R.drawable.sym_chevron_right else R.drawable.sym_expand_more, str(if (row.collapsed) R.string.action_expand else R.string.action_collapse), look.muted) {
                if (!collapsed.add(row.pid)) collapsed.remove(row.pid)
                render()
            }
        } else {
            View(context)
        }
        addView(fold, LinearLayout.LayoutParams(dp(36), dp(44)))
        addView(TextView(context).apply {
            text = row.label.ifBlank { str(R.string.task_manager_unknown_command) }
            look(15.5f, look.ink)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val stop = if (row.stopping) {
            FrameLayout(context).apply {
                addView(CircularProgressIndicator(context).apply {
                    isIndeterminate = true
                    indicatorSize = dp(20)
                    trackThickness = dp(2)
                }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            }
        } else {
            context.iconButton(R.drawable.sym_close, str(R.string.running_stop, row.label), look.bad) { process(row.pid)?.let(::stop) }
        }
        addView(stop, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    private fun showDetails(p: ProcessInfo) {
        val sheet = Sheet(context, p.displayCommand.ifBlank { str(R.string.task_manager_process_title, p.pid) })
        val owner = when {
            p.ownerInstallId != null -> installs.firstOrNull { it.id == p.ownerInstallId }?.let { DistroRegistry.displayLabel(it) } ?: p.ownerInstallId
            p.orphanRootfsId != null -> str(R.string.task_manager_uninstalled_rootfs, p.orphanRootfsId)
            else -> str(R.string.task_manager_unknown_rootfs)
        }
        fun line(name: Int, value: String) = context.row(str(name), value.ifBlank { str(R.string.task_manager_unknown) })
        sheet.add(
            context.group(
                line(R.string.task_manager_detail_distro, owner),
                line(R.string.task_manager_detail_pid, p.pid.toString()),
                line(R.string.task_manager_detail_guest_command, p.guestCommand),
                line(R.string.task_manager_detail_cwd, p.cwd),
                line(R.string.task_manager_detail_android_command_line, p.cmdline),
            ),
            10,
        )
        val button = context.button(str(R.string.action_stop), ButtonKind.DANGER) {
            sheet.close()
            stop(p)
        }
        button.isEnabled = !marks().isStopping(p)
        details = p.pid to button
        sheet.onClosed = { if (details?.second === button) details = null }
        sheet.add(button, 14)
        sheet.show()
    }

    private fun stop(p: ProcessInfo) {
        if (marks().isStopping(p) || !stopping.add(p.pid)) return
        render()
        scope.launch {
            try {
                runInterruptible(Dispatchers.IO) { ProcessScanner.stop(p) }
            } finally {
                stopping.remove(p.pid)
            }
            refresh()
        }
    }

    /** As when uninstalling: looks again until nothing is left, so nothing slips through by starting more. */
    private fun stopAll(id: String) {
        val inst = installs.firstOrNull { it.id == id } ?: return
        val name = DistroRegistry.displayLabel(inst)
        context.ask(str(R.string.processes_stop_title, name), str(R.string.running_exit_text, name), str(R.string.action_stop_all), danger = true) {
            if (!stoppingDistros.add(id)) return@ask
            render()
            scope.launch {
                try {
                    runInterruptible(Dispatchers.IO) {
                        ProcessScanner.killAllInRootfs(store.rootfsDir(id).absolutePath, id, includeChroot = inst.method == ChrootMethod.KEY, log = {})
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("tawc", "stopping all of $id failed", e)
                } finally {
                    stoppingDistros.remove(id)
                }
                refresh()
            }
        }
    }

    private companion object {
        const val EVERY_MS = 2_000L

        /** Deeper ones would have no room left for their name. */
        const val DEEPEST = 6
    }
}
