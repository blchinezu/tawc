package me.phie.tawc.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

/**
 * An 8x4 source with padded luma rows and NV21-style interleaved
 * chroma (pixel stride 2), as Android cameras deliver it. Every sample
 * is distinct, so each output pixel names the source pixel it came from.
 * What native code makes of the same maps: compositor/src/camera_frame.rs.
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
            YuvGather.Plane(ByteBuffer.wrap(y), yRow, 1),
            YuvGather.Plane(ByteBuffer.wrap(vu.copyOfRange(1, vu.size)), 8, 2),
            YuvGather.Plane(ByteBuffer.wrap(vu.copyOfRange(0, vu.size - 1)), 8, 2),
        )
    }

    private class Out(val w: Int, val h: Int, val b: ByteArray) {
        fun y(x: Int, yy: Int) = b[yy * w + x].toInt() and 0xff
        fun u(x: Int, yy: Int) = b[w * h + yy * (w / 2) + x].toInt() and 0xff
        fun v(x: Int, yy: Int) = b[w * h + (w / 2) * (h / 2) + yy * (w / 2) + x].toInt() and 0xff
    }

    private val refuses = YuvGather.Native { _, _, _, _, _ -> false }

    private fun run(rotation: Int, w: Int, h: Int): Out {
        val (y, u, v) = planes()
        val out = ByteArray(w * h * 3 / 2)
        YuvGather(refuses).convert(sw, sh, y, u, v, rotation, w, h, ByteBuffer.wrap(out))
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
        val g = YuvGather(refuses)
        val out = ByteArray(8 * 4 * 3 / 2)
        g.convert(sw, sh, y, u, v, 0, 8, 4, ByteBuffer.wrap(out))
        g.convert(sw, sh, y, u, v, 180, 8, 4, ByteBuffer.wrap(out))
        assertEquals(srcY(7, 3), Out(8, 4, out).y(0, 0))
    }

    /** The same numbers as plan_from_kotlin in camera_frame.rs. */
    @Test
    fun `the plan native code gets`() {
        val (y, u, v) = planes()
        var plan = IntArray(0)
        val g = YuvGather { p, _, _, _, _ -> plan = p; true }
        g.convert(sw, sh, y, u, v, 90, 8, 4, ByteBuffer.allocate(48))
        assertArrayEquals(intArrayOf(8, 4, 2, 0, 2, 4, 1, 3, 5, 7, 20, 0, 2, 6, 0), plan)
    }

    /** Carries a plan out sample by sample. */
    private val naive = YuvGather.Native { p, y, u, v, out ->
        val (w, h, vx, vy, vw) = p
        val vh = p[5]
        var at = 6
        var base = 0
        for ((i, src) in listOf(y, u, v).withIndex()) {
            val f = if (i == 0) 1 else 2
            if (i == 2) at -= (vh + vw) / 2
            for (o in 0 until (w / f) * (h / f)) out.put(base + o, if (i == 0) 16 else -128)
            for (yy in 0 until vh / f) for (x in 0 until vw / f) {
                val o = base + (vy / f + yy) * (w / f) + vx / f + x
                out.put(o, src.get(p[at + yy] + p[at + vh / f + x]))
            }
            at += (vh + vw) / f
            base += (w / f) * (h / f)
        }
        true
    }

    @Test
    fun `the plan means the same picture as the slow way`() {
        val rnd = java.util.Random(1)
        fun plane(w: Int, h: Int, ps: Int, pad: Int): YuvGather.Plane {
            val b = ByteArray((w * ps + pad) * (h - 1) + (w - 1) * ps + 1).also { rnd.nextBytes(it) }
            return YuvGather.Plane(ByteBuffer.wrap(b), w * ps + pad, ps)
        }
        val sizes = listOf(8 to 4, 34 to 18, 64 to 48, 66 to 130)
        for ((w, h) in sizes) for (ps in 1..2) for (pad in listOf(0, 13)) {
            val y = plane(w, h, 1, pad)
            val u = plane(w / 2, h / 2, ps, pad)
            val v = plane(w / 2, h / 2, ps, pad)
            for (turn in listOf(0, 90, 180, 270)) for ((ow, oh) in sizes + (h to w) + (320 to 180)) {
                val a = ByteArray(ow * oh * 3 / 2)
                val b = ByteArray(ow * oh * 3 / 2)
                YuvGather(refuses).convert(w, h, y, u, v, turn, ow, oh, ByteBuffer.wrap(a))
                YuvGather(naive).convert(w, h, y, u, v, turn, ow, oh, ByteBuffer.wrap(b))
                assertArrayEquals("${w}x$h $ps $pad turned $turn to ${ow}x$oh", a, b)
            }
        }
    }

    @Test
    fun `different strides for U and V go the slow way`() {
        val (y, u, _) = planes()
        val v = YuvGather.Plane(ByteBuffer.wrap(ByteArray(8) { srcV(it % 4, it / 4).toByte() }), 4, 1)
        val out = ByteArray(48)
        YuvGather { _, _, _, _, _ -> error("asked native code") }
            .convert(sw, sh, y, u, v, 0, 8, 4, ByteBuffer.wrap(out))
        val o = Out(8, 4, out)
        for (yy in 0 until 2) for (x in 0 until 4) assertEquals(srcV(x, yy), o.v(x, yy))
    }

    @Test
    fun `black frame`() {
        val b = Out(4, 2, YuvGather.black(4, 2))
        assertEquals(16, b.y(3, 1))
        assertEquals(128, b.u(0, 0))
        assertEquals(128, b.v(1, 0))
    }
}
