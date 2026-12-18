package me.phie.tawc.launcher

import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.launcher.RunningApp.LaunchRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [RunningApp.hosts]: which window a tile tap brings forward. */
class RunningAppTest {
    private fun window(activityId: String, desktopId: String, lastFocused: Long = 0, installId: String = "") = OpenWindow(
        activityId = activityId, title = "", appId = desktopId, desktopId = desktopId, desktopName = "",
        iconPath = "", installId = installId, focused = false, fullscreen = false, lastFocusedAtMillis = lastFocused,
    )

    @Test
    fun nothingRunning() {
        assertEquals(emptyList<String>(), RunningApp.hosts(emptyList(), emptyList(), "arch", "firefox"))
        val other = listOf(window("a1", "chromium"))
        assertEquals(emptyList<String>(), RunningApp.hosts(emptyList(), other, "arch", "firefox"))
    }

    @Test
    fun liveLaunchOfTheEntry() {
        val launches = listOf(LaunchRef("launch-1", "arch", "firefox", live = true))
        // Still on its splash: no window record yet.
        assertEquals(listOf("launch-1"), RunningApp.hosts(launches, emptyList(), "arch", "firefox"))
        // A shortcut's own id never matches a window's app id; its launch does.
        val shortcut = listOf(LaunchRef("launch-2", "arch", "shortcut-9", live = true))
        assertEquals(
            listOf("launch-2"),
            RunningApp.hosts(shortcut, listOf(window("launch-2", "firefox")), "arch", "shortcut-9"),
        )
    }

    @Test
    fun endedLaunchDoesNotCount() {
        val launches = listOf(LaunchRef("launch-1", "arch", "firefox", live = false))
        assertEquals(emptyList<String>(), RunningApp.hosts(launches, emptyList(), "arch", "firefox"))
    }

    @Test
    fun mostRecentlyFocusedWindowFirst() {
        val launches = listOf(LaunchRef("launch-1", "arch", "firefox", live = true))
        // The registry hands windows over most recently focused first.
        val windows = listOf(window("activity-7", "firefox", 20), window("launch-1", "firefox", 10))
        assertEquals(listOf("activity-7", "launch-1"), RunningApp.hosts(launches, windows, "arch", "firefox"))
    }

    @Test
    fun anotherDistrosLaunchIsNotOurs() {
        val launches = listOf(LaunchRef("launch-1", "debian", "firefox", live = true))
        val windows = listOf(window("launch-1", "firefox"))
        assertEquals(emptyList<String>(), RunningApp.hosts(launches, windows, "arch", "firefox"))
        assertEquals(listOf("launch-1"), RunningApp.hosts(launches, windows, "debian", "firefox"))
    }

    /** A window whose distro is known counts for that distro only. */
    @Test
    fun windowsCountForTheirOwnDistro() {
        val windows = listOf(
            window("activity-1", "firefox", installId = "debian"),
            window("activity-2", "firefox", installId = "arch"),
        )
        assertEquals(listOf("activity-2"), RunningApp.hosts(emptyList(), windows, "arch", "firefox"))
        assertEquals(listOf("activity-1"), RunningApp.hosts(emptyList(), windows, "debian", "firefox"))
        assertEquals(emptyList<String>(), RunningApp.hosts(emptyList(), windows, "void", "firefox"))
    }

    @Test
    fun liveStates() {
        assertTrue(RunningApp.isLive(LaunchState.Waiting))
        assertTrue(RunningApp.isLive(LaunchState.Shown))
        assertTrue(RunningApp.isLive(LaunchState.TimedOut))
        assertFalse(RunningApp.isLive(LaunchState.Exited(1)))
        assertFalse(RunningApp.isLive(LaunchState.Failed("x")))
        assertFalse(RunningApp.isLive(LaunchState.Closing))
        assertFalse(RunningApp.isLive(LaunchState.Closed))
    }
}
