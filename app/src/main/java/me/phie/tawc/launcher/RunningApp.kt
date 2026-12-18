package me.phie.tawc.launcher

import me.phie.tawc.compositor.OpenWindow

/**
 * Which open window a tap on a running app's tile brings forward instead
 * of starting the program again (notes/launcher.md, "Tap on a running
 * app"). Pure, so it is unit-tested.
 */
internal object RunningApp {
    /** A [Launch], reduced to what the choice needs. [live]: its splash
     *  task is waiting for the window or showing it. */
    data class LaunchRef(val id: String, val installId: String, val desktopId: String, val live: Boolean)

    /**
     * Hosts (`ActivityId`s) showing [desktopId] of [installId], best first.
     *
     * A live launch of this entry is certain. A window that only matches
     * by desktop id (a second window, or a program started from a
     * terminal) counts too if it is this distro's, or its distro is
     * unknown and its host doesn't belong to another distro's launch.
     * [windows] is most recently focused first and decides the order; a
     * launch still on its splash has no window and goes last.
     */
    fun hosts(
        launches: Collection<LaunchRef>,
        windows: List<OpenWindow>,
        installId: String,
        desktopId: String,
    ): List<String> {
        val mine = launches
            .filter { it.live && it.installId == installId && it.desktopId == desktopId }
            .map { it.id }
        val otherDistros = launches.filter { it.installId != installId }.mapTo(HashSet()) { it.id }
        val shown = windows
            .filter {
                it.activityId in mine || (
                    it.desktopId == desktopId &&
                        if (it.installId.isEmpty()) it.activityId !in otherDistros else it.installId == installId
                    )
            }
            .map { it.activityId }
        return (shown + mine).distinct()
    }

    /** Whether a launch in [state] still has, or may still get, a window. */
    fun isLive(state: LaunchState): Boolean = when (state) {
        LaunchState.Waiting, LaunchState.Handoff, LaunchState.TimedOut,
        LaunchState.Matched, LaunchState.Shown -> true
        else -> false
    }
}
