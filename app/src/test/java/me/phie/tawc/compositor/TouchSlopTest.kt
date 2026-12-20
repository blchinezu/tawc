package me.phie.tawc.compositor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchSlopTest {
    @Test
    fun jitterInsideTheSlopIsHeldBack() {
        val s = TouchSlop(20f)
        s.down(0, 100f, 100f)
        assertFalse(s.moved(0, 100f, 100f))
        assertFalse(s.moved(0, 112f, 112f))
    }

    @Test
    fun leavingTheSlopSendsAndKeepsSending() {
        val s = TouchSlop(20f)
        s.down(0, 100f, 100f)
        assertTrue(s.moved(0, 121f, 100f))
        // Back near the start: a drag that returns still moves.
        assertTrue(s.moved(0, 101f, 100f))
    }

    @Test
    fun fingersAreTrackedApart() {
        val s = TouchSlop(20f)
        s.down(0, 0f, 0f)
        s.down(1, 500f, 500f)
        assertTrue(s.moved(0, 50f, 0f))
        assertFalse(s.moved(1, 505f, 505f))
    }

    @Test
    fun aNewDownStartsInsideAgain() {
        val s = TouchSlop(20f)
        s.down(0, 0f, 0f)
        assertTrue(s.moved(0, 50f, 0f))
        s.up(0)
        s.down(0, 0f, 0f)
        assertFalse(s.moved(0, 5f, 0f))
    }

    @Test
    fun unknownFingersPass() {
        assertTrue(TouchSlop(20f).moved(3, 0f, 0f))
    }
}
