package me.phie.tawc

import me.phie.tawc.DeskFullscreen.APP
import me.phie.tawc.DeskFullscreen.BARS
import me.phie.tawc.DeskFullscreen.OFF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeskFullscreenTest {
    private val window = DeskFullscreen.Window()

    @Test
    fun aWindowGoesInWithThemAndOutWithoutThem() {
        assertNull(window.change(OFF, fullscreen = false))
        assertEquals(true, window.change(APP, fullscreen = false))
        assertNull(window.change(APP, fullscreen = true))
        assertEquals(false, window.change(OFF, fullscreen = true))
        assertNull(window.change(OFF, fullscreen = false))
    }

    @Test
    fun oneThatWasInFullscreenStaysThere() {
        assertNull(window.change(APP, fullscreen = true))
        assertNull(window.change(OFF, fullscreen = true))
    }

    @Test
    fun leavingItByHandHoldsUntilTheyConnectAgain() {
        window.change(APP, fullscreen = false)
        window.isNow(true)
        window.isNow(false)
        assertNull(window.change(APP, fullscreen = false))
        // A film's own fullscreen isn't theirs to end.
        window.isNow(true)
        assertNull(window.change(OFF, fullscreen = true))
        assertEquals(true, window.change(APP, fullscreen = false))
    }

    @Test
    fun hiddenBarsAreNotTheProgramsFullscreen() {
        assertNull(window.change(BARS, fullscreen = false))
        assertEquals(BARS, window.mode)
        assertEquals(true, window.change(APP, fullscreen = false))
        assertEquals(false, window.change(BARS, fullscreen = true))
        assertNull(window.change(OFF, fullscreen = false))
    }
}
