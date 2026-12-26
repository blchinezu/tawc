package me.phie.tawc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RefreshRateTest {
    @Test
    fun `picks the fastest mode`() {
        assertEquals(120_000, RefreshRate.maxUsableMhz(listOf(60f, 120f, 30f, 60f)))
        assertEquals(59_940, RefreshRate.maxUsableMhz(listOf(59.94f)))
    }

    @Test
    fun `implausible rates are dropped`() {
        assertEquals(90_000, RefreshRate.maxUsableMhz(listOf(90f, 1000f, 0f)))
        assertNull(RefreshRate.maxUsableMhz(listOf(0f, 1000f)))
        assertNull(RefreshRate.maxUsableMhz(emptyList()))
    }

    /** The same cases as `half_is_the_most_without_input` in display_speed.rs. */
    @Test
    fun `half is the most without input`() {
        for ((rates, most) in listOf(
            listOf(120_000, 96_000, 60_000, 24_000) to 60_000,
            listOf(119_880, 59_940) to 59_940,
            listOf(120_000, 59_940) to 59_940,
            listOf(119_880, 60_000) to 60_000,
            listOf(144_000, 120_000, 90_000, 72_000, 60_000) to 72_000,
            listOf(165_000, 120_000, 60_000) to 60_000,
            listOf(90_000, 60_000, 30_000) to 60_000,
            listOf(120_000, 90_000) to 90_000,
            listOf(60_000, 30_000, 10_000) to 60_000,
            listOf(120_000) to 120_000,
            listOf(50_000, 25_000) to 50_000,
            emptyList<Int>() to 0,
        )) assertEquals("$rates", most, RefreshRate.unusedMhz(rates))
    }

    @Test
    fun `a minimum leaves the rates from there on`() {
        val rates = listOf(120_000, 59_940, 30_000, 10_000)
        assertEquals(rates, RefreshRate.from(0, rates))
        assertEquals(listOf(120_000, 59_940), RefreshRate.from(60, rates))
        assertEquals(listOf(120_000), RefreshRate.from(144, rates))
        // 23.976 is 24.
        assertEquals(listOf(60_000, 23_976), RefreshRate.from(24, listOf(60_000, 23_976, 10_000)))
        assertEquals(emptyList<Int>(), RefreshRate.from(60, emptyList()))
    }
}
