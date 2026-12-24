package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangeHoldTest {
    private val hold = ChangeHold(5_000)

    @Test
    fun endsAfterTheLastChange() {
        assertFalse(hold.held)
        assertTrue(hold.changed(1_000))
        assertTrue(hold.held)
        assertFalse(hold.changed(3_000))
        // Asked 5 s after the first change: 2 s are left from the last.
        assertEquals(2_000, hold.left(6_000))
        assertTrue(hold.held)
        assertEquals(0, hold.left(8_000))
        assertFalse(hold.held)
    }

    /** Output every second for an hour switches the screen flag once. */
    @Test
    fun steadyOutputSwitchesOnce() {
        var starts = 0
        var checkAt = Long.MAX_VALUE
        for (now in 0L..3_600_000L step 1_000) {
            if (now >= checkAt) checkAt = now + hold.left(now).also { assertTrue(it > 0) }
            if (hold.changed(now)) {
                starts++
                checkAt = now + 5_000
            }
        }
        assertEquals(1, starts)
    }

    @Test
    fun aLaterChangeStartsAgain() {
        hold.changed(0)
        assertEquals(0, hold.left(5_000))
        assertTrue(hold.changed(60_000))
        assertEquals(5_000, hold.left(60_000))
    }

    /** A timer that ran late (the CPU slept) ends the hold all the same. */
    @Test
    fun lateCheck() {
        hold.changed(0)
        assertEquals(0, hold.left(900_000))
        assertFalse(hold.held)
    }
}
