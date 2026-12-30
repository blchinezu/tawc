package me.phie.tawc.compositor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoneModifierTest {
    private val keys = LoneModifier()
    private val ctrl = 113
    private val alt = 57

    private fun tap(key: Int): Boolean {
        keys.down(key)
        return keys.up(key)
    }

    @Test
    fun tapped() {
        assertTrue(tap(alt))
        // Also after ordinary keys.
        keys.other()
        assertTrue(tap(alt))
        assertTrue(tap(ctrl))
    }

    @Test
    fun heldForAnotherKey() {
        keys.down(alt)
        keys.other()
        assertFalse(keys.up(alt))
        assertTrue(tap(alt))
        keys.down(ctrl)
        keys.down(alt)
        keys.other()
        assertFalse(keys.up(alt))
        assertFalse(keys.up(ctrl))
        assertTrue(tap(ctrl))
    }

    @Test
    fun severalTogether() {
        keys.down(ctrl)
        keys.down(alt)
        assertFalse(keys.up(ctrl))
        assertFalse(keys.up(alt))
    }
}
