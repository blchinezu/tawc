package me.phie.tawc.camera

import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A camera without a camera, listed after the real ones in debug
 * builds: 75% colour bars (BT.601 limited range) over the top three
 * quarters and a white square bouncing along the dark bottom quarter,
 * so motion and frame rate show. Separates the V4L2 path from Camera2
 * when something doesn't work.
 */
internal class TestPatternSource : CameraSource {
    override val card = "TAWC test pattern"
    override val sizes = listOf(
        intArrayOf(1280, 720, 30), intArrayOf(640, 480, 30), intArrayOf(320, 240, 30),
    )

    private val running = ConcurrentHashMap<Stream, Thread>()

    override fun start(stream: Stream) {
        running[stream] = thread(name = "tawc-camera-pattern", isDaemon = true) { run(stream) }
    }

    override fun stop(stream: Stream) {
        running.remove(stream)?.interrupt()
    }

    private fun run(stream: Stream) {
        val pattern = Pattern(stream.width, stream.height)
        val frame = ByteArray(pattern.size)
        val period = 1_000_000_000L / stream.fps
        var next = System.nanoTime()
        var n = 0
        try {
            while (running[stream] === Thread.currentThread()) {
                val now = System.nanoTime()
                if (next - now > 0) {
                    Thread.sleep((next - now) / 1_000_000, ((next - now) % 1_000_000).toInt())
                } else if (now - next > period) {
                    next = now
                }
                next += period
                val ts = System.nanoTime()
                if (!stream.wants(ts)) continue
                pattern.render(n++, frame)
                stream.send(ts) { it.put(frame) }
            }
        } catch (_: InterruptedException) {
        }
    }

    private class Pattern(val w: Int, val h: Int) {
        val size = w * h * 3 / 2
        private val base = ByteArray(size)
        private val box = (h / 8) and 1.inv()

        init {
            val bars = arrayOf(
                intArrayOf(180, 128, 128), intArrayOf(162, 44, 142), intArrayOf(131, 156, 44),
                intArrayOf(112, 72, 58), intArrayOf(84, 184, 198), intArrayOf(65, 100, 212),
                intArrayOf(35, 212, 114),
            )
            val barsH = h * 3 / 4
            for (y in 0 until h) {
                for (x in 0 until w) {
                    base[y * w + x] = (if (y < barsH) bars[x * 7 / w][0] else 32).toByte()
                }
            }
            val cw = w / 2
            val ch = h / 2
            val u = w * h
            val v = u + cw * ch
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    val c = if (y * 2 < barsH) bars[x * 2 * 7 / w] else null
                    base[u + y * cw + x] = (c?.get(1) ?: 128).toByte()
                    base[v + y * cw + x] = (c?.get(2) ?: 128).toByte()
                }
            }
        }

        fun render(n: Int, out: ByteArray) {
            System.arraycopy(base, 0, out, 0, size)
            if (box == 0) return
            val span = w - box
            val pos = (n * 8) % (2 * span)
            val x0 = if (pos < span) pos else 2 * span - pos
            val y0 = (h * 3 / 4 + (h / 4 - box) / 2) and 1.inv()
            for (y in y0 until y0 + box) Arrays.fill(out, y * w + x0, y * w + x0 + box, 235.toByte())
        }
    }
}
