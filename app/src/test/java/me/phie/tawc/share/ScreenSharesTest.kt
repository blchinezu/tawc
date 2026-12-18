package me.phie.tawc.share

import me.phie.tawc.compositor.OpenWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [ScreenShares.requesterName]: who the picker says is asking. */
class ScreenSharesTest {
    private fun window(desktopId: String, desktopName: String, appId: String = desktopId) = OpenWindow(
        activityId = desktopId, title = "", appId = appId, desktopId = desktopId, desktopName = desktopName,
        iconPath = "", installId = "", focused = false, fullscreen = false, lastFocusedAtMillis = 0,
    )

    private val windows = listOf(window("org.gnome.Nautilus", "Files"), window("firefox-esr", "Firefox ESR"))

    @Test
    fun namedAfterItsWindow() {
        assertEquals("Firefox ESR", ScreenShares.requesterName("firefox-esr", windows))
        assertEquals("Files", ScreenShares.requesterName("nautilus", windows))
    }

    @Test
    fun namedAfterItsProgramWithoutOne() {
        assertEquals("obs", ScreenShares.requesterName("obs", windows))
        assertEquals("foo", ScreenShares.requesterName("foo", listOf(window("foo", ""))))
    }

    @Test
    fun unknown() = assertNull(ScreenShares.requesterName("", windows))
}
