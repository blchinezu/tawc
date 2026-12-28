package me.phie.tawc.battery

import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.tasks.GuestServices

/** The processes of one running app: its windows' ([roots]) and the sessions that are its own (`app_group.rs`). */
internal class AppGroup(
    val roots: IntArray,
    val sids: IntArray,
    /** There is a terminal in it: whatever else runs there isn't the app's. */
    val tty: Boolean,
) {
    companion object {
        /** The apps that the windows' processes [pids] belong to. Blocking. */
        fun of(pids: Collection<Int>): List<AppGroup> =
            if (pids.isEmpty()) emptyList()
            else parse(NativeBridge.nativeAppGroups(pids.distinct().toIntArray(), GuestServices.leaders()).orEmpty())

        fun parse(text: String): List<AppGroup> = text.lines().filter { it.isNotEmpty() }.map { line ->
            val (roots, sids, tty) = line.split(';')
            fun ints(s: String) = s.split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray()
            AppGroup(ints(roots), ints(sids), tty == "1")
        }
    }
}
