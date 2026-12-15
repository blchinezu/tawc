package me.phie.tawc.compositor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [KeyboardGate]: the soft keyboard waits for the user. */
class KeyboardGateTest {
    @Test
    fun programFocusingAFieldByItselfDoesNotRaise() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000))
        assertTrue(gate.wanted)
    }

    @Test
    fun requestRightAfterATouchRaises() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertTrue(gate.requested(1_000 + KeyboardGate.AFTER_TOUCH_MS))
    }

    @Test
    fun requestLongAfterATouchDoesNot() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertFalse(gate.requested(1_001 + KeyboardGate.AFTER_TOUCH_MS))
    }

    @Test
    fun tapOnAFieldThatAlreadyWantsItRaises() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000))
        gate.touched(5_000)
        assertTrue(gate.tapSettled())
        // A replayed request (window focus came back) keeps it up.
        assertTrue(gate.requested(60_000))
    }

    @Test
    fun tapThatMovedFocusAwayDoesNot() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000))
        gate.touched(5_000)
        gate.withdrawn(5_050)
        assertFalse(gate.tapSettled())
        assertFalse(gate.wanted)
    }

    @Test
    fun movingBetweenFieldsWhileTypingKeepsIt() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertTrue(gate.requested(1_100))
        gate.withdrawn(9_000)
        assertTrue(gate.requested(9_000 + KeyboardGate.CONTINUITY_MS))
        gate.withdrawn(20_000)
        assertFalse(gate.requested(20_001 + KeyboardGate.CONTINUITY_MS))
    }

    @Test
    fun aFieldThatNeverRaisedGivesNoContinuity() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000))
        gate.withdrawn(2_000)
        assertFalse(gate.requested(2_100))
    }
}
