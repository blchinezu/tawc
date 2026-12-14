package me.phie.tawc

import org.junit.Assert.assertEquals
import org.junit.Test

/** [afterSelectedTabClosed]: notes/terminal.md "Lifecycle". */
class DistroHomeTabPolicyTest {
    @Test
    fun lastTerminalClosesTheApp() {
        assertEquals(AfterClose.CloseApp, afterSelectedTabClosed(index = 0, left = 0, backToApps = false))
    }

    @Test
    fun otherwiseRightNeighbourThenLeft() {
        assertEquals(AfterClose.Tab(1), afterSelectedTabClosed(index = 1, left = 2, backToApps = false))
        assertEquals(AfterClose.Tab(1), afterSelectedTabClosed(index = 2, left = 2, backToApps = false))
    }

    @Test
    fun runsFromTheAppsTabReturnThere() {
        assertEquals(AfterClose.Apps, afterSelectedTabClosed(index = 0, left = 0, backToApps = true))
        assertEquals(AfterClose.Apps, afterSelectedTabClosed(index = 0, left = 3, backToApps = true))
    }
}
