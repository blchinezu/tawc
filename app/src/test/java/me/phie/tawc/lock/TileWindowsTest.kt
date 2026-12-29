package me.phie.tawc.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TileWindowsTest {
    private val left = ArrayList<String>()
    private val windows = TileWindows<String>(left::add)

    @Test
    fun aTileLocksWithTheLastOfItsWindows() {
        windows.shown("w1", "d/ssh")
        windows.shown("w2", "d/ssh")
        windows.shown("w3", "d/zen")
        windows.hidden("w1")
        assertTrue(left.isEmpty())
        // From one window of a tile to another: the next one is shown first.
        windows.shown("w1", "d/ssh")
        windows.hidden("w2")
        assertTrue(left.isEmpty())
        windows.hidden("w1")
        assertEquals(listOf("d/ssh"), left)
        // Told twice, or never shown.
        windows.hidden("w1")
        windows.hidden("other")
        assertEquals(listOf("d/ssh"), left)
        windows.hidden("w3")
        assertEquals(listOf("d/ssh", "d/zen"), left)
    }

    @Test
    fun aWindowCanTurnOutToBeAnotherTiles() {
        windows.shown("w", "d/a")
        windows.shown("w", "d/a")
        assertTrue(left.isEmpty())
        windows.shown("w", "d/b")
        assertEquals(listOf("d/a"), left)
    }

    @Test
    fun aClosedWindowIsForgotten() {
        windows.shown("w", "d/a")
        windows.waiting["w"] = "a"
        windows.forget("w")
        assertTrue(windows.waiting.isEmpty())
        // Opened anew, its tile asks.
        assertEquals(listOf("d/a"), left)
        windows.hidden("w")
        assertEquals(listOf("d/a"), left)
    }
}
