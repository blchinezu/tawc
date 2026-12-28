package me.phie.tawc.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppGroupTest {
    @Test
    fun readsWhatTheCompositorFound() {
        val (browser, terminal) = AppGroup.parse("4377,4500;4370;0\n5000;;1\n")
        assertEquals(listOf(4377, 4500), browser.roots.toList())
        assertEquals(listOf(4370), browser.sids.toList())
        assertEquals(false, browser.tty)
        assertEquals(listOf(5000), terminal.roots.toList())
        assertEquals(emptyList<Int>(), terminal.sids.toList())
        assertTrue(terminal.tty)
        assertEquals(0, AppGroup.parse("").size)
    }
}
