package me.phie.tawc

import org.junit.Assert.assertEquals
import org.junit.Test

class RecentsBlurTest {
    /** A pixel of the smallest copy covers a letter, on any display. */
    @Test
    fun halvedUntilLettersAreGone() {
        assertEquals(1, RecentsBlur.halvings(1f))
        assertEquals(1, RecentsBlur.halvings(8f))
        assertEquals(3, RecentsBlur.halvings(16 * 1.7f))
        assertEquals(4, RecentsBlur.halvings(16 * 2.625f))
        assertEquals(4, RecentsBlur.halvings(16 * 4f))
    }
}
