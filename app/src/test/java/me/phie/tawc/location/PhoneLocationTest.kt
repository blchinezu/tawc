package me.phie.tawc.location

import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.notify.Fix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLocationTest {
    private fun window(pid: Int, visible: Boolean, distro: String = "d") =
        OpenWindow("a$pid$visible", "", "", "", "", "", distro, focused = false, fullscreen = false, lastFocusedAtMillis = 0, pid = pid, visible = visible)

    @Test
    fun onlyWhileAWindowOfTheProgramShows() {
        assertTrue(PhoneLocation.onScreen(5, "d", listOf(window(5, false), window(5, true))))
        assertFalse(PhoneLocation.onScreen(5, "d", listOf(window(5, false), window(6, true))))
        assertFalse(PhoneLocation.onScreen(5, "d", emptyList()))
        // Its window isn't known: one of its distro has to show.
        assertTrue(PhoneLocation.onScreen(5, "d", listOf(window(6, true))))
        assertFalse(PhoneLocation.onScreen(5, "d", listOf(window(6, true, distro = "e"))))
        assertTrue(PhoneLocation.onScreen(0, "d", listOf(window(0, false), window(7, true))))
    }

    @Test
    fun providers() {
        val all = listOf("passive", "network", "fused", "gps")
        assertEquals(listOf("fused"), PhoneLocation.choose(all, exact = true, fused = true))
        assertEquals(listOf("network", "gps"), PhoneLocation.choose(all, exact = true, fused = false))
        assertEquals(listOf("network"), PhoneLocation.choose(all, exact = false, fused = false))
        assertEquals(listOf("gps"), PhoneLocation.choose(listOf("passive", "gps"), exact = false, fused = true))
    }

    @Test
    fun aRoughPositionDoesntReplaceAnExactOne() {
        fun fix(accuracy: Double?, at: Long) = Fix(0.0, 0.0, accuracy, null, null, null, at)
        assertTrue(PhoneLocation.counts(null, fix(2000.0, 0)))
        assertFalse(PhoneLocation.counts(fix(5.0, 0), fix(40.0, 1_000)))
        assertTrue(PhoneLocation.counts(fix(5.0, 0), fix(9.0, 1_000)))
        assertTrue(PhoneLocation.counts(fix(5.0, 0), fix(40.0, 11_000)))
        assertFalse(PhoneLocation.counts(fix(5.0, 0), fix(null, 1_000)))
    }
}
