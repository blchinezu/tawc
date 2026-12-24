package me.phie.tawc.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class PaceTest {
    /** Pictures taken per second from a [camera] fps camera, each up to [lateMs] late. */
    private fun rate(fps: Int, camera: Int, lateMs: Int): Double {
        val rnd = Random(1)
        val times = List(camera * 100) { it * 1_000_000_000L / camera + (rnd.nextDouble() * lateMs * 1e6).toLong() }.sorted()
        val pace = Pace(fps)
        return times.count { t -> pace.wants(t).also { if (it) pace.took(t) } } / 100.0
    }

    @Test
    fun `late pictures don't cost others`() {
        for (late in listOf(0, 3, 6, 10, 15, 25)) assertEquals("$late ms", 30.0, rate(30, 30, late), 0.3)
    }

    @Test
    fun `a slower program gets the rate it asked for`() {
        for (late in listOf(0, 10, 25)) for (fps in listOf(5, 10, 15, 20, 25)) {
            assertEquals("$fps at $late ms", fps.toDouble(), rate(fps, 30, late), 0.3)
        }
    }

    @Test
    fun `a slower camera gives all it has`() {
        for (late in listOf(0, 10, 25)) assertEquals(17.0, rate(30, 17, late), 0.1)
    }

    @Test
    fun `no burst after a gap`() {
        val pace = Pace(30)
        pace.took(0)
        val ms = 1_000_000L
        val after = (0 until 100).map { (5000 + it) * ms }.count { t -> pace.wants(t).also { if (it) pace.took(t) } }
        assertTrue("$after in 100 ms", after <= 5)
    }
}
