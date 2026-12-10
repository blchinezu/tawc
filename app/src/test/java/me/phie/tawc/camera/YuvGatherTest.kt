package me.phie.tawc.camera

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * An 8x4 source with padded luma rows and NV21-style interleaved
 * chroma (pixel stride 2), as Android cameras deliver it. Every sample
 * is distinct, so each output pixel names the source pixel it came from.
 */
class YuvGatherTest {
    private val sw = 8
    private val sh = 4

    private fun srcY(x: Int, y: Int) = y * sw + x + 1
    private fun srcU(x: Int, y: Int) = 100 + y * 4 + x
    private fun srcV(x: Int, y: Int) = 200 + y * 4 + x

    private fun planes(): Triple<YuvGather.Plane, YuvGather.Plane, YuvGather.Plane> {
        val yRow = 10
        val y = ByteArray(yRow * (sh - 1) + sw) { 0xee.toByte() }
        for (yy in 0 until sh) for (x in 0 until sw) y[yy * yRow + x] = srcY(x, yy).toByte()
        // V U V U ... rows of 4 pairs; the U plane starts one byte in.
        val vu = ByteArray(8 * 2)
        for (yy in 0 until 2) for (x in 0 until 4) {
            vu[yy * 8 + x * 2] = srcV(x, yy).toByte()
            vu[yy * 8 + x * 2 + 1] = srcU(x, yy).toByte()
        }
        return Triple(
            YuvGather.Plane(y, yRow, 1),
            YuvGather.Plane(vu.copyOfRange(1, vu.size), 8, 2),
            YuvGather.Plane(vu.copyOfRange(0, vu.size - 1), 8, 2),
        )
    }

    private class Out(val w: Int, val h: Int, val b: ByteArray) {
        fun y(x: Int, yy: Int) = b[yy * w + x].toInt() and 0xff
        fun u(x: Int, yy: Int) = b[w * h + yy * (w / 2) + x].toInt() and 0xff
        fun v(x: Int, yy: Int) = b[w * h + (w / 2) * (h / 2) + yy * (w / 2) + x].toInt() and 0xff
    }

    private fun run(rotation: Int, w: Int, h: Int): Out {
        val (y, u, v) = planes()
        val out = ByteArray(w * h * 3 / 2)
        YuvGather().convert(sw, sh, y, u, v, rotation, w, h, out)
        return Out(w, h, out)
    }

    @Test
    fun `no rotation at the same size copies`() {
        val o = run(0, 8, 4)
        for (y in 0 until 4) for (x in 0 until 8) assertEquals(srcY(x, y), o.y(x, y))
        for (y in 0 until 2) for (x in 0 until 4) {
            assertEquals(srcU(x, y), o.u(x, y))
            assertEquals(srcV(x, y), o.v(x, y))
        }
    }

    @Test
    fun `half turn`() {
        val o = run(180, 8, 4)
        for (y in 0 until 4) for (x in 0 until 8) assertEquals(srcY(7 - x, 3 - y), o.y(x, y))
        for (y in 0 until 2) for (x in 0 until 4) assertEquals(srcU(3 - x, 1 - y), o.u(x, y))
    }

    @Test
    fun `quarter turn clockwise puts the bottom left corner top left`() {
        val o = run(90, 4, 8)
        assertEquals(srcY(0, 3), o.y(0, 0))
        assertEquals(srcY(0, 0), o.y(3, 0))
        for (y in 0 until 8) for (x in 0 until 4) assertEquals(srcY(y, 3 - x), o.y(x, y))
        for (y in 0 until 4) for (x in 0 until 2) {
            assertEquals(srcU(y, 1 - x), o.u(x, y))
            assertEquals(srcV(y, 1 - x), o.v(x, y))
        }
    }

    @Test
    fun `three quarter turn`() {
        val o = run(270, 4, 8)
        for (y in 0 until 8) for (x in 0 until 4) assertEquals(srcY(7 - y, x), o.y(x, y))
        for (y in 0 until 4) for (x in 0 until 2) assertEquals(srcV(3 - y, x), o.v(x, y))
    }

    @Test
    fun `same orientation crops the centre`() {
        val o = run(0, 4, 4)
        for (y in 0 until 4) for (x in 0 until 4) assertEquals(srcY(x + 2, y), o.y(x, y))
        for (y in 0 until 2) for (x in 0 until 2) assertEquals(srcU(x + 1, y), o.u(x, y))
    }

    @Test
    fun `smaller output samples`() {
        val o = run(0, 4, 2)
        for (y in 0 until 2) for (x in 0 until 4) assertEquals(srcY(2 * x + 1, 2 * y + 1), o.y(x, y))
    }

    @Test
    fun `portrait picture in landscape output gets bars`() {
        // Upright 4x8 scaled by 1/2 into the middle two columns.
        val o = run(90, 8, 4)
        for (y in 0 until 4) for (x in 0 until 8) {
            val want = if (x == 2 || x == 3) srcY(2 * y + 1, 3 - (2 * (x - 2) + 1)) else 16
            assertEquals("($x,$y)", want, o.y(x, y))
        }
        for (y in 0 until 2) for (x in 0 until 4) {
            if (x != 1) assertEquals(128, o.u(x, y))
        }
    }

    @Test
    fun `reused gather follows a new rotation`() {
        val (y, u, v) = planes()
        val g = YuvGather()
        val out = ByteArray(8 * 4 * 3 / 2)
        g.convert(sw, sh, y, u, v, 0, 8, 4, out)
        g.convert(sw, sh, y, u, v, 180, 8, 4, out)
        assertEquals(srcY(7, 3), Out(8, 4, out).y(0, 0))
    }

    @Test
    fun `black frame`() {
        val b = Out(4, 2, YuvGather.black(4, 2))
        assertEquals(16, b.y(3, 1))
        assertEquals(128, b.u(0, 0))
        assertEquals(128, b.v(1, 0))
    }
}
