package me.phie.tawc.camera

import me.phie.tawc.compositor.NativeBridge
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a camera's YUV 4:2:0 image (any row and pixel strides, as
 * `YUV_420_888` planes come) into an upright I420 frame of another
 * size: a clockwise rotation by a multiple of 90 degrees, then a centre
 * crop (same orientation) or a fit with black bars (landscape output
 * from an upright portrait picture), and nearest-neighbour scaling.
 *
 * All of it is one gather per plane: source offset = rows[y] + cols[x],
 * two tables rebuilt only when the geometry changes. [native] carries
 * them out (compositor/src/camera_frame.rs); the loop here is the slow
 * way, for what it refuses.
 */
internal class YuvGather(
    private val native: Native = Native { plan, y, u, v, out -> NativeBridge.nativeCameraFrame(plan, y, u, v, out) },
) {
    /** One source plane: its bytes from index 0, and its strides. */
    class Plane(val data: ByteBuffer, val rowStride: Int, val pixelStride: Int)

    /** Fills `out` as the plan says, or returns false. All buffers direct. */
    fun interface Native {
        fun convert(plan: IntArray, y: ByteBuffer, u: ByteBuffer, v: ByteBuffer, out: ByteBuffer): Boolean
    }

    private class Map(val vx: Int, val vy: Int, val rows: IntArray, val cols: IntArray)

    private var key: IntArray? = null
    private var maps = emptyArray<Map>()

    /** The maps for [native], in the layout camera_frame.rs describes. */
    private var plan: IntArray? = null

    /**
     * Fill [out] (at least outW * outH * 3 / 2 bytes, from index 0) from a
     * srcW x srcH image. [rotation] is the clockwise turn that makes it
     * upright. All sizes even.
     */
    fun convert(
        srcW: Int, srcH: Int, y: Plane, u: Plane, v: Plane,
        rotation: Int, outW: Int, outH: Int, out: ByteBuffer,
    ) {
        val k = intArrayOf(
            srcW, srcH, y.rowStride, y.pixelStride, u.rowStride, u.pixelStride,
            v.rowStride, v.pixelStride, rotation, outW, outH,
        )
        if (!k.contentEquals(key)) {
            val g = geometry(srcW, srcH, rotation, outW, outH)
            maps = arrayOf(
                plane(g, 1, srcW, srcH, y, rotation),
                plane(g, 2, srcW, srcH, u, rotation),
                plane(g, 2, srcW, srcH, v, rotation),
            )
            // Android promises the same strides for U and V.
            val same = u.rowStride == v.rowStride && u.pixelStride == v.pixelStride
            plan = if (same) plan(outW, outH, maps[0], maps[1]) else null
            key = k
        }
        if (plan?.let { native.convert(it, y.data, u.data, v.data, out) } == true) return
        val cw = outW / 2
        val ch = outH / 2
        gather(y.data, maps[0], out, 0, outW, outH, Y_BLACK)
        gather(u.data, maps[1], out, outW * outH, cw, ch, C_GREY)
        gather(v.data, maps[2], out, outW * outH + cw * ch, cw, ch, C_GREY)
    }

    /**
     * Luma geometry. vx, vy, vw, vh: the output region the picture
     * covers. wx, wy, ww, wh: the part of the upright source it shows.
     * uw, uh: the upright source size.
     */
    private class Geo(
        val vx: Int, val vy: Int, val vw: Int, val vh: Int,
        val wx: Double, val wy: Double, val ww: Double, val wh: Double,
        val uw: Int, val uh: Int,
    )

    private fun geometry(sw: Int, sh: Int, r: Int, ow: Int, oh: Int): Geo {
        val uw = if (r % 180 == 0) sw else sh
        val uh = if (r % 180 == 0) sh else sw
        return if ((uw >= uh) != (ow >= oh)) {
            // Different orientations: show all of it.
            val s = min(ow.toDouble() / uw, oh.toDouble() / uh)
            val vw = ((uw * s).roundToInt() and 1.inv()).coerceIn(2, ow)
            val vh = ((uh * s).roundToInt() and 1.inv()).coerceIn(2, oh)
            Geo(((ow - vw) / 2) and 1.inv(), ((oh - vh) / 2) and 1.inv(), vw, vh,
                0.0, 0.0, uw.toDouble(), uh.toDouble(), uw, uh)
        } else {
            // Fill the frame, cropping the longer side.
            val s = max(ow.toDouble() / uw, oh.toDouble() / uh)
            val ww = ow / s
            val wh = oh / s
            Geo(0, 0, ow, oh, (uw - ww) / 2, (uh - wh) / 2, ww, wh, uw, uh)
        }
    }

    /** Tables for one plane at 1/[f] of luma resolution. */
    private fun plane(g: Geo, f: Int, srcW: Int, srcH: Int, p: Plane, r: Int): Map {
        val sw = srcW / f
        val sh = srcH / f
        val uw = g.uw / f
        val uh = g.uh / f
        val vw = g.vw / f
        val vh = g.vh / f
        val rs = p.rowStride
        val ps = p.pixelStride
        // Upright source coordinate of output index i along one axis.
        fun at(i: Int, n: Int, w0: Double, wl: Double, lim: Int): Int =
            (w0 / f + (i + 0.5) * (wl / f) / n).toInt().coerceIn(0, lim - 1)
        val rows = IntArray(vh) { yy ->
            val uy = at(yy, vh, g.wy, g.wh, uh)
            when (r) {
                0 -> uy * rs
                90 -> uy * ps
                180 -> (sh - 1 - uy) * rs
                else -> (sw - 1 - uy) * ps
            }
        }
        val cols = IntArray(vw) { xx ->
            val ux = at(xx, vw, g.wx, g.ww, uw)
            when (r) {
                0 -> ux * ps
                90 -> (sh - 1 - ux) * rs
                180 -> (sw - 1 - ux) * ps
                else -> ux * rs
            }
        }
        return Map(g.vx / f, g.vy / f, rows, cols)
    }

    private fun plan(ow: Int, oh: Int, y: Map, c: Map): IntArray =
        intArrayOf(ow, oh, y.vx, y.vy, y.cols.size, y.rows.size) + y.rows + y.cols + c.rows + c.cols

    private fun gather(src: ByteBuffer, m: Map, out: ByteBuffer, base: Int, ow: Int, oh: Int, fill: Byte) {
        val cols = m.cols
        val vEnd = m.vy + m.rows.size
        val hEnd = m.vx + cols.size
        for (y in 0 until oh) {
            val o = base + y * ow
            if (y < m.vy || y >= vEnd) {
                for (i in o until o + ow) out.put(i, fill)
                continue
            }
            for (i in o until o + m.vx) out.put(i, fill)
            val a = m.rows[y - m.vy]
            var p = o + m.vx
            for (x in cols.indices) out.put(p++, src.get(a + cols[x]))
            for (i in o + hEnd until o + ow) out.put(i, fill)
        }
    }

    companion object {
        const val Y_BLACK: Byte = 16
        const val C_GREY: Byte = -128  // 128

        /** A black I420 frame. */
        fun black(w: Int, h: Int): ByteArray = ByteArray(w * h * 3 / 2).also {
            Arrays.fill(it, 0, w * h, Y_BLACK)
            Arrays.fill(it, w * h, it.size, C_GREY)
        }
    }
}
