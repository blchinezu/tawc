package me.phie.tawc.tasks

import me.phie.tawc.install.Installation
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class TaskListTest {
    private fun proc(pid: Int, parent: Int = 1, owner: String? = "deb", name: String = "p$pid") =
        ProcessInfo(pid, parent, owner, if (owner == null) "old" else null, name, name, "/", name, name, false)

    private fun inst(id: String) = Installation(id, "debian", "arm64", "tawcroot", 0, "")

    private fun groups(procs: List<ProcessInfo>, only: String? = null, marks: TaskMarks = TaskMarks()) = taskGroups(
        listOf(inst("arch"), inst("deb")), ProcessScanner.ScanResult(procs), only, marks, { it.id }, { "gone $it" },
    )

    /** What [listEdits] does to a list of views. */
    private fun <K> apply(old: List<K>, new: List<K>): Pair<List<K>, Int> {
        val views = old.toMutableList()
        val edits = listEdits(old, new)
        for (e in edits) when (e) {
            is ListEdit.Remove -> views.removeAt(e.at)
            is ListEdit.Insert -> views.add(e.at, new[e.item])
        }
        return views to edits.size
    }

    @Test
    fun treeByPid() {
        val procs = listOf(proc(30, 10), proc(10), proc(20, 10), proc(21, 20))
        assertEquals(listOf(10 to 0, 20 to 1, 21 to 2, 30 to 1), taskRows(procs, TaskMarks()).map { it.pid to it.depth })
        val collapsed = taskRows(procs, TaskMarks(collapsedPids = setOf(20)))
        assertEquals(listOf(10, 20, 30), collapsed.map { it.pid })
        assertEquals(listOf(false, true, false), collapsed.map { it.collapsed })
    }

    @Test
    fun groupsInInstallOrderThenLeftovers() {
        val procs = listOf(proc(5, owner = null), proc(10), proc(11, owner = "arch"))
        assertEquals(listOf("arch", "deb", "gone old"), groups(procs).map { it.title })
        assertEquals(listOf("deb"), groups(procs, only = "deb").map { it.title })
        assertEquals(emptyList<TaskGroup>(), groups(emptyList()))
    }

    @Test
    fun stoppingMarksOnlyWhatStops() {
        val procs = listOf(proc(10), proc(11), proc(12, owner = "arch"))
        val one = groups(procs, marks = TaskMarks(stoppingPids = setOf(11)))
        assertEquals(listOf(false, false, true), one.flatMap { g -> g.rows.map { it.stopping } })
        val all = groups(procs, marks = TaskMarks(stoppingInstallIds = setOf("deb")))
        assertEquals(listOf(false, true), all.map { it.stopping })
        assertEquals(listOf(false, true, true), all.flatMap { g -> g.rows.map { it.stopping } })
    }

    /** A refresh changes nothing on screen when only unseen details did. */
    @Test
    fun unseenDetailsKeepTheRows() {
        val procs = listOf(proc(10), proc(11, 10))
        assertEquals(groups(procs), groups(procs.map { it.copy(cwd = "/tmp", cmdline = "other") }))
    }

    @Test
    fun onlyTheChangedRowIsReplaced() {
        val old = taskRows(listOf(proc(10), proc(11), proc(12)), TaskMarks())
        val new = taskRows(listOf(proc(10), proc(11, name = "bash"), proc(12)), TaskMarks())
        assertEquals(listOf(ListEdit.Remove(1), ListEdit.Insert(1, 1)), listEdits(old, new))
        assertEquals(emptyList<ListEdit>(), listEdits(old, old.toList()))
    }

    @Test
    fun aProcessThatEndsLeavesTheOthers() {
        assertEquals(listOf(ListEdit.Remove(1)), listEdits(listOf(1, 2, 3), listOf(1, 3)))
        assertEquals(listOf(ListEdit.Insert(0, 0)), listEdits(listOf(2, 3), listOf(1, 2, 3)))
        assertEquals(listOf(ListEdit.Insert(2, 2)), listEdits(listOf(1, 2), listOf(1, 2, 3)))
    }

    @Test
    fun editsAlwaysArrive() {
        val random = Random(1)
        repeat(500) {
            val old = (1..12).shuffled(random).take(random.nextInt(13))
            val new = (1..12).shuffled(random).take(random.nextInt(13))
            assertEquals(new, apply(old, new).first)
        }
    }
}
