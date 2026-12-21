package me.phie.tawc.compositor

import me.phie.tawc.compositor.KeyboardGate.Settled
import org.junit.Assert.assertEquals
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
        assertEquals(Settled.SHOW, gate.tapSettled())
        // A replayed request (window focus came back) keeps it up.
        assertTrue(gate.requested(60_000))
    }

    @Test
    fun tapThatMovedFocusAwayDoesNot() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000))
        gate.touched(5_000)
        gate.withdrawn(5_050)
        assertEquals(Settled.NOTHING, gate.tapSettled())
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

    /** GNOME System Monitor: text input is on for the whole window, with no
     *  text field in sight. */
    @Test
    fun tapWhereNoTextFieldIsDoesNot() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000, KeyboardGate.NEVER))
        gate.touched(5_000)
        assertEquals(Settled.NOTHING, gate.tapSettled())
        assertFalse(gate.requested(5_100, KeyboardGate.NEVER))
        gate.touched(9_000, mouse = true)
        assertEquals(Settled.NOTHING, gate.tapSettled())
    }

    /** Files' preferences: the search opens without asking; its caret's
     *  place comes shortly after the field itself. */
    @Test
    fun caretShowingUpAfterTheTapRaises() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertFalse(gate.requested(1_010, KeyboardGate.NEVER))
        assertFalse(gate.requested(1_030, KeyboardGate.CLICK))
        assertTrue(gate.requested(1_030, KeyboardGate.CARET))
        assertEquals(Settled.NOTHING, gate.tapSettled())
    }

    @Test
    fun caretMovingByItselfDoesNot() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertFalse(gate.requested(5_000, KeyboardGate.CLICK))
        assertFalse(gate.requested(5_000, KeyboardGate.CARET))
        // Nor does a touch after it: the moment is over.
        gate.touched(9_000)
        assertEquals(Settled.NOTHING, gate.tapSettled())
    }

    @Test
    fun programThatAsksDecidesAboutTouches() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000, KeyboardGate.CLICK))
        gate.touched(5_000)
        assertEquals(Settled.NOTHING, gate.tapSettled())
        assertTrue(gate.requested(5_020, KeyboardGate.ASKED))
        // The user closed it by hand and taps the field again.
        gate.touched(20_000)
        assertTrue(gate.requested(20_020, KeyboardGate.ASKED))
    }

    /** GTK asks for touches only. */
    @Test
    fun mouseClickStillRaisesForAProgramThatAsks() {
        val gate = KeyboardGate()
        assertFalse(gate.requested(1_000, KeyboardGate.CLICK))
        gate.touched(5_000, mouse = true)
        assertEquals(Settled.SHOW, gate.tapSettled())
    }

    /** Tap from one field into another: stays up, the program asks. */
    @Test
    fun touchIntoAnotherFieldKeepsIt() {
        val gate = KeyboardGate()
        assertTrue(gate.requested(1_000, KeyboardGate.ASKED))
        gate.touched(9_000)
        gate.withdrawn(9_010)
        assertTrue(gate.requested(9_011, KeyboardGate.CLICK))
        assertTrue(gate.requested(9_080, KeyboardGate.ASKED))
        assertEquals(Settled.NOTHING, gate.tapSettled())
    }

    /** Tap that closes the search: up until it is clear nobody asks. */
    @Test
    fun touchOutOfAFieldLowersIt() {
        val gate = KeyboardGate()
        assertTrue(gate.requested(1_000, KeyboardGate.ASKED))
        gate.touched(9_000)
        gate.withdrawn(9_010)
        assertTrue(gate.requested(9_011, KeyboardGate.CLICK))
        assertEquals(Settled.HIDE, gate.tapSettled())
        assertEquals(Settled.NOTHING, gate.tapSettled())
        assertFalse(gate.requested(60_000, KeyboardGate.CLICK))
    }

    /** Tab key to the next field, in a program that asks. */
    @Test
    fun typingOnToTheNextFieldKeepsItForAProgramThatAsks() {
        val gate = KeyboardGate()
        gate.touched(1_000)
        assertTrue(gate.requested(1_050, KeyboardGate.ASKED))
        gate.withdrawn(9_000)
        assertFalse(gate.requested(9_001, KeyboardGate.NEVER))
        assertTrue(gate.requested(9_020, KeyboardGate.CLICK))
        assertEquals(Settled.NOTHING, gate.tapSettled())
    }

    @Test
    fun showAtStartRaisesTheFieldTheProgramFocusedAsItStarted() {
        val gate = KeyboardGate()
        gate.showAtStart = true
        assertTrue(gate.requested(30_000))
    }

    @Test
    fun showAtStartLeavesNoFieldInSightAlone() {
        val gate = KeyboardGate()
        gate.showAtStart = true
        assertFalse(gate.requested(1_000, KeyboardGate.NEVER))
        // Still the start: the field shows up later.
        assertTrue(gate.requested(2_000, KeyboardGate.TAP))
    }

    @Test
    fun showAtStartEndsWithTheFirstTouch() {
        val gate = KeyboardGate()
        gate.showAtStart = true
        gate.touched(1_000)
        gate.touched(1_050)
        assertFalse(gate.showAtStart)
        // A program focusing a field long after the tap waits again.
        assertFalse(gate.requested(10_000))
    }
}
