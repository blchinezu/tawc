package me.phie.tawc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnSpeedTest {
    /** A Galaxy S23's. */
    private val s23 = listOf(120_000, 96_000, 60_000, 48_000, 30_000, 24_000, 10_000)

    private var now = 5_000L

    /** [seconds] of [perSecond] draws on a display that follows. */
    private fun OwnSpeed.play(seconds: Int, perSecond: Int, fastest: Int = 120_000): List<Int> {
        val rates = mutableListOf<Int>()
        val from = now
        var (exact, drawn, look) = Triple(now.toDouble(), 0L, now)
        while (now < from + seconds * 1000L) {
            exact += 1_000_000.0 / (if (mhz == 0) fastest else mhz)
            now = exact.toLong()
            val before = mhz
            val due = (now - from) * perSecond / 1000
            val check = due > drawn && drew(now)
            drawn = due
            if (check || now >= look) look = check(now)?.let { now + it } ?: Long.MAX_VALUE
            if (mhz != before) rates += mhz
        }
        return rates
    }

    @Test
    fun `slows down after the last input`() {
        for ((draws, mhz) in listOf(0 to 10_000, 2 to 10_000, 5 to 10_000, 9 to 24_000, 16 to 30_000, 40 to 60_000, 60 to 60_000)) {
            val speed = OwnSpeed(s23, now)
            assertEquals(emptyList<Int>(), speed.play(2, draws))
            assertEquals("$draws", listOf(mhz), speed.play(20, draws))
            assertTrue(speed.input(now))
            assertFalse(speed.input(now))
            assertEquals(0, speed.mhz)
        }
    }

    @Test
    fun `is fast again when more moves`() {
        val speed = OwnSpeed(s23, now)
        speed.play(9, 1)
        assertEquals(listOf(24_000, 60_000), speed.play(1, 60))
        assertEquals(listOf(10_000), speed.play(9, 1))
        // A status line, and then text.
        assertEquals(listOf(24_000), speed.play(9, 9))
        assertEquals(listOf(60_000), speed.play(1, 60))
        assertEquals(24_000, speed.play(9, 9).last())
    }

    @Test
    fun `only names rates the display has`() {
        for ((rates, still) in listOf(listOf(60_000) to 0, emptyList<Int>() to 0, listOf(90_000, 60_000) to 60_000, listOf(120_000, 90_000) to 90_000)) {
            val speed = OwnSpeed(rates, now)
            speed.play(9, 0, rates.maxOrNull() ?: 60_000)
            assertEquals("$rates", still, speed.mhz)
        }
        assertEquals(60_000, OwnSpeed(s23, now).usualMhz)
        assertEquals(0, OwnSpeed(listOf(60_000), now).usualMhz)
    }

    @Test
    fun `never the fastest without input`() {
        for ((rates, most) in listOf(s23 to 60_000, listOf(120_000, 90_000) to 90_000, listOf(144_000, 120_000, 72_000) to 72_000)) {
            for (draws in listOf(0, 9, 16, 30, 60, 120)) {
                val speed = OwnSpeed(rates, now)
                speed.play(4, draws, rates.first())
                val asked = listOf(speed.mhz) + speed.play(30, draws, rates.first())
                assertTrue("$draws on $rates: $asked", asked.all { it in 1..most })
            }
        }
    }

    @Test
    fun `not slower than the minimum`() {
        assertEquals(listOf(30_000), OwnSpeed(RefreshRate.from(30, s23), now).play(8, 0))
        assertEquals(listOf(60_000), OwnSpeed(RefreshRate.from(60, s23), now).play(8, 9))
        assertEquals(emptyList<Int>(), OwnSpeed(RefreshRate.from(120, s23), now).play(8, 0))
    }
}
