package me.phie.tawc.tasks

import me.phie.tawc.install.Installation

/** What one process row shows; an equal row keeps its views. */
internal data class TaskRow(
    val pid: Int,
    val label: String,
    val depth: Int,
    val hasChildren: Boolean,
    val collapsed: Boolean,
    val stopping: Boolean,
)

/** One card of the task manager: a distro, or an uninstalled one's leftovers. */
internal data class TaskGroup(
    val key: String,
    val title: String,
    /** Null for leftovers, which have no "Stop all". */
    val installId: String?,
    val stopping: Boolean,
    val rows: List<TaskRow>,
)

/** What the user did to the list. */
internal class TaskMarks(
    val collapsedPids: Set<Int> = emptySet(),
    val stoppingPids: Set<Int> = emptySet(),
    val stoppingInstallIds: Set<String> = emptySet(),
) {
    fun isStopping(p: ProcessInfo): Boolean =
        p.pid in stoppingPids || (p.ownerInstallId != null && p.ownerInstallId in stoppingInstallIds)
}

/**
 * The cards for [result], in the order of [installs], leftovers last.
 * [only]: just that distro's.
 */
internal fun taskGroups(
    installs: List<Installation>,
    result: ProcessScanner.ScanResult,
    only: String?,
    marks: TaskMarks,
    installLabel: (Installation) -> String,
    orphanLabel: (String) -> String,
): List<TaskGroup> {
    val byInstall = result.groupedByInstall()
    val groups = ArrayList<TaskGroup>()
    for (inst in installs) {
        if (only != null && inst.id != only) continue
        val procs = byInstall[inst.id] ?: continue
        groups += TaskGroup(
            "install:${inst.id}", installLabel(inst), inst.id, inst.id in marks.stoppingInstallIds, taskRows(procs, marks),
        )
    }
    if (only == null) {
        // Stable order across ticks: the scanner doesn't guarantee one.
        for ((id, procs) in result.orphans().groupBy { it.orphanRootfsId ?: "?" }.toSortedMap()) {
            groups += TaskGroup("orphan:$id", orphanLabel(id), null, false, taskRows(procs, marks))
        }
    }
    return groups
}

/** [procs] as a tree, children under their parents, by pid. */
internal fun taskRows(procs: List<ProcessInfo>, marks: TaskMarks): List<TaskRow> {
    if (procs.isEmpty()) return emptyList()
    val collapsedPids = marks.collapsedPids
    val byPid = procs.associateBy { it.pid }
    val childrenByParent = procs
        .filter { it.parentPid in byPid && it.parentPid != it.pid }
        .groupBy { it.parentPid }
        .mapValues { (_, children) -> children.sortedBy { it.pid } }
    val roots = procs
        .filter { it.parentPid !in byPid || it.parentPid == it.pid }
        .sortedBy { it.pid }
    val rows = ArrayList<TaskRow>(procs.size)
    val visited = HashSet<Int>(procs.size)

    fun append(process: ProcessInfo, depth: Int) {
        if (!visited.add(process.pid)) return
        val children = childrenByParent[process.pid].orEmpty()
        val isCollapsed = process.pid in collapsedPids
        rows += TaskRow(
            process.pid, process.displayCommand, depth, children.isNotEmpty(), isCollapsed, marks.isStopping(process),
        )
        if (!isCollapsed) {
            for (child in children) append(child, depth + 1)
        }
    }

    fun hiddenByCollapsedAncestor(process: ProcessInfo): Boolean {
        val seen = HashSet<Int>()
        var parentPid = process.parentPid
        while (seen.add(parentPid)) {
            if (parentPid in collapsedPids) return true
            val parent = byPid[parentPid] ?: return false
            if (parent.parentPid == parent.pid) return false
            parentPid = parent.parentPid
        }
        return false
    }

    for (root in roots) append(root, 0)
    for (p in procs.sortedBy { it.pid }) {
        if (!hiddenByCollapsedAncestor(p)) append(p, 0)
    }
    return rows
}

/** One step of [listEdits] on a list of views. */
internal sealed interface ListEdit {
    data class Remove(val at: Int) : ListEdit
    data class Insert(val at: Int, val item: Int) : ListEdit
}

/**
 * The steps, in order, that turn a list with the keys [old] into one with
 * the keys [new]; `Insert.item` indexes [new]. Keys are unique. An item in
 * both stays where it is, untouched, unless its neighbours changed order.
 */
internal fun <K> listEdits(old: List<K>, new: List<K>): List<ListEdit> {
    val edits = ArrayList<ListEdit>()
    val now = ArrayList(old)
    val wanted = new.toHashSet()
    for (i in now.indices.reversed()) {
        if (now[i] !in wanted) {
            now.removeAt(i)
            edits += ListEdit.Remove(i)
        }
    }
    for ((i, key) in new.withIndex()) {
        if (i < now.size && now[i] == key) continue
        val from = now.indexOf(key)
        if (from >= 0) {
            now.removeAt(from)
            edits += ListEdit.Remove(from)
        }
        now.add(i, key)
        edits += ListEdit.Insert(i, i)
    }
    return edits
}
