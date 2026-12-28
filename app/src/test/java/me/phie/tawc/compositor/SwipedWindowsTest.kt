package me.phie.tawc.compositor

import me.phie.tawc.battery.BrowserReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SwipedWindowsTest {
    private val report = BrowserReport(
        listOf(BrowserReport.Window(1, "", false), BrowserReport.Window(4, "tawc:app:chat", true)), emptyList(),
    )

    @Test
    fun findsTheBrowsersWindow() {
        assertEquals(4, SwipedWindows.windowToClose(report, "tawc:app:chat", isSite = true))
        // A normal one: that which was asked last.
        assertEquals(0, SwipedWindows.windowToClose(report, "zen", isSite = false))
    }

    @Test
    fun aWindowTheBrowserHasNotReportedYetIsNotMistakenForAnother() {
        assertNull(SwipedWindows.windowToClose(report, "tawc:app:mail", isSite = true))
        assertNull(SwipedWindows.windowToClose(null, "zen", isSite = false))
    }
}
