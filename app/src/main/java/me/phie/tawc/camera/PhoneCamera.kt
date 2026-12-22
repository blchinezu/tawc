package me.phie.tawc.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import me.phie.tawc.session.Capture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * One Android camera (Camera2) as a [CameraSource]. The camera is open
 * exactly while some Linux client streams from it, at the size of the
 * largest stream when it opened; every stream gets its own conversion
 * from those images ([YuvGather]), turned upright for the way the phone
 * is held.
 *
 * [Capture] asks for the permission when the first stream starts and
 * keeps the camera while TAWC is in the background. When another app
 * takes it, or a stream starts in the background, the device is lost;
 * streams then get black frames, and the camera is reopened every
 * [RETRY_NS] until it works again.
 */
internal class PhoneCamera private constructor(
    private val context: Context,
    private val id: String,
    private val facing: Int,
    private val sensorOrientation: Int,
    private val yuvSizes: List<Size>,
    private val fpsRanges: List<Range<Int>>,
    private val continuousAf: Boolean,
) : CameraSource {

    override val card = when (facing) {
        CameraCharacteristics.LENS_FACING_FRONT -> "Front camera"
        CameraCharacteristics.LENS_FACING_BACK -> "Back camera"
        else -> "External camera $id"
    }

    override val sizes: List<IntArray> = run {
        val fps = (fpsRanges.maxOfOrNull { it.upper } ?: 30).coerceIn(1, 30)
        val big = yuvSizes.maxBy { it.width * it.height }
        OFFERED.filter { o -> yuvSizes.any { it.width >= o[0] && it.height >= o[1] } }
            .map { intArrayOf(it[0], it[1], fps) }
            .ifEmpty { listOf(intArrayOf(big.width, big.height, fps)) }
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val handler = Handler(HandlerThread("tawc-camera-$id").apply { start() }.looper)
    private val executor = Executor { handler.post(it) }
    private val streams = CopyOnWriteArrayList<Stream>()

    // Everything below belongs to the camera thread.
    private class Out(val gather: YuvGather, val frame: ByteArray) {
        var black: ByteArray? = null
    }
    private val outs = HashMap<Stream, Out>()
    private var active = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var opening = false
    private var lastTryNs = 0L
    private var lastFrameNs = 0L
    private var failureLogged = false
    private var yBuf = ByteArray(0)
    private var uBuf = ByteArray(0)
    private var vBuf = ByteArray(0)

    override fun start(stream: Stream) {
        streams.add(stream)
        handler.post { update() }
    }

    override fun stop(stream: Stream) {
        streams.remove(stream)
        handler.post { update() }
    }

    private fun update() {
        outs.keys.retainAll(streams.toSet())
        if (streams.isEmpty()) {
            if (active) {
                active = false
                handler.removeCallbacks(tick)
                closeCamera()
                Capture.end(Capture.Kind.CAMERA)
                DeviceOrientation.release()
                Log.i(TAG, "camera $id: closed")
            }
            return
        }
        if (!active) {
            active = true
            failureLogged = false
            lastFrameNs = System.nanoTime()
            DeviceOrientation.acquire(context)
            Capture.begin(Capture.Kind.CAMERA)
            handler.post(tick)
        }
        open()
    }

    private fun open() {
        if (device != null || opening || streams.isEmpty()) return
        lastTryNs = System.nanoTime()
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail("no camera permission yet", null)
            // Soon after the user allows it.
            lastTryNs += ASKED_RETRY_NS - RETRY_NS
            return
        }
        opening = true
        try {
            manager.openCamera(id, executor, deviceCallback)
        } catch (e: Exception) {
            opening = false
            fail("open failed", e)
        }
    }

    /** Logged once per loss, so a backgrounded TAWC retrying every 2 s stays quiet. */
    private fun fail(what: String, e: Throwable?) {
        if (failureLogged) return
        failureLogged = true
        Log.w(TAG, "camera $id: $what", e)
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(d: CameraDevice) {
            opening = false
            if (streams.isEmpty()) {
                d.close()
                return
            }
            device = d
            configure(d)
        }

        override fun onDisconnected(d: CameraDevice) {
            opening = false
            if (device === d) closeCamera() else d.close()
            fail("disconnected", null)
        }

        override fun onError(d: CameraDevice, error: Int) {
            opening = false
            if (device === d) closeCamera() else d.close()
            fail("error $error", null)
        }
    }

    private fun configure(d: CameraDevice) {
        val want = streams.maxByOrNull { it.width * it.height } ?: return
        val size = pickSize(want.width, want.height)
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        r.setOnImageAvailableListener({ onImage(it) }, handler)
        reader = r
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (device !== d) {
                    s.close()
                    return
                }
                session = s
                try {
                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(r.surface)
                        pickFps(want.fps)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        if (continuousAf) {
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                    }.build()
                    s.setRepeatingRequest(req, null, handler)
                    failureLogged = false
                    Log.i(TAG, "camera $id: streaming ${size.width}x${size.height}")
                } catch (e: Exception) {
                    fail("capture failed", e)
                    closeCamera()
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                fail("configure failed", null)
                closeCamera()
            }
        }
        try {
            d.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(r.surface)),
                    executor,
                    callback,
                ),
            )
        } catch (e: Exception) {
            fail("session failed", e)
            closeCamera()
        }
    }

    private fun closeCamera() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            device?.close()
        } catch (_: Exception) {
        }
        reader?.close()
        session = null
        device = null
        reader = null
    }

    private fun onImage(r: ImageReader) {
        val img = try {
            r.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return
        val now = System.nanoTime()
        lastFrameNs = now
        val ready = ArrayList<Pair<Stream, ByteArray>>(2)
        try {
            val want = streams.filter { it.wants(now) }
            if (want.isEmpty()) return
            val p = img.planes
            yBuf = copy(p[0], yBuf)
            uBuf = copy(p[1], uBuf)
            vBuf = copy(p[2], vBuf)
            val y = YuvGather.Plane(yBuf, p[0].rowStride, p[0].pixelStride)
            val u = YuvGather.Plane(uBuf, p[1].rowStride, p[1].pixelStride)
            val v = YuvGather.Plane(vBuf, p[2].rowStride, p[2].pixelStride)
            val rot = rotation()
            for (s in want) {
                val o = out(s)
                o.gather.convert(img.width, img.height, y, u, v, rot, s.width, s.height, o.frame)
                ready += s to o.frame
            }
        } finally {
            img.close()
        }
        for ((s, f) in ready) s.send(f, now)
    }

    private fun out(s: Stream) = outs.getOrPut(s) {
        Out(YuvGather(), ByteArray(s.width * s.height * 3 / 2))
    }

    private fun copy(p: Image.Plane, cur: ByteArray): ByteArray {
        val b = p.buffer
        b.rewind()
        val n = b.remaining()
        val a = if (cur.size >= n) cur else ByteArray(n)
        b.get(a, 0, n)
        return a
    }

    private fun rotation() = uprightTurn(facing, sensorOrientation, DeviceOrientation.degrees)

    /** Black frames while the camera is lost or stalled; also retries opening it. */
    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val now = System.nanoTime()
            if (device == null && !opening && now - lastTryNs > RETRY_NS) open()
            if (now - lastFrameNs > STALL_NS) {
                for (s in streams) {
                    if (!s.wants(now)) continue
                    val o = out(s)
                    s.send(o.black ?: YuvGather.black(s.width, s.height).also { o.black = it }, now)
                }
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun pickSize(w: Int, h: Int): Size =
        yuvSizes.firstOrNull { it.width == w && it.height == h }
            ?: yuvSizes.filter { it.width * h == it.height * w && it.width >= w }.minByOrNull { it.width }
            ?: yuvSizes.filter { it.width >= w && it.height >= h }.minByOrNull { it.width * it.height }
            ?: yuvSizes.maxBy { it.width * it.height }

    /** Adaptive down to 10 fps or so in low light, up to [fps]. */
    private fun pickFps(fps: Int): Range<Int>? {
        val same = fpsRanges.filter { it.upper == fps }
        if (same.isNotEmpty()) {
            return same.filter { it.lower >= 10 }.minByOrNull { it.lower } ?: same.minBy { it.lower }
        }
        return fpsRanges.filter { it.upper > fps }.minByOrNull { it.upper }
            ?: fpsRanges.maxByOrNull { it.upper }
    }

    companion object {
        private const val TAG = "tawc"
        private const val RETRY_NS = 2_000_000_000L
        private const val ASKED_RETRY_NS = 300_000_000L
        private const val STALL_NS = 500_000_000L
        private const val TICK_MS = 100L

        /** Sizes offered to Linux when the camera has at least that many pixels. */
        private val OFFERED = listOf(
            intArrayOf(1280, 720), intArrayOf(640, 480), intArrayOf(1920, 1080),
            intArrayOf(640, 360), intArrayOf(320, 240),
        )

        /** Bigger capture sizes cost too much to convert at 30 fps. */
        private const val MAX_CAPTURE_AREA = 1920 * 1080

        /**
         * Clockwise turn that makes the picture upright, Camera2's
         * JPEG_ORIENTATION rule. [device] counts like
         * [OrientationEventListener]: 90 is the phone turned clockwise
         * (left side up), the opposite sense of a display rotation.
         */
        fun uprightTurn(facing: Int, sensor: Int, device: Int): Int = when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> (sensor - device + 360) % 360
            CameraCharacteristics.LENS_FACING_BACK -> (sensor + device) % 360
            else -> sensor  // an external camera doesn't turn with the phone
        }

        fun create(context: Context, manager: CameraManager, id: String): PhoneCamera? {
            val c = try {
                manager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                return null
            }
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
                it.width % 2 == 0 && it.height % 2 == 0 && it.width * it.height <= MAX_CAPTURE_AREA &&
                    map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) <= 34_000_000L
            }
            if (sizes.isEmpty()) return null
            val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.contains(CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
            return PhoneCamera(
                context.applicationContext,
                id,
                c.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_EXTERNAL,
                c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                sizes,
                c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty(),
                af,
            )
        }
    }
}

/**
 * How the phone is held, from the accelerometer (so a locked screen
 * rotation doesn't matter): 0, 90, 180 or 270 as
 * [OrientationEventListener] counts, with some hysteresis. Lying flat
 * keeps the last value. Listens only while a camera is in use.
 */
internal object DeviceOrientation {
    @Volatile
    var degrees = 0
        private set

    private var users = 0
    private var listener: OrientationEventListener? = null

    @Synchronized
    fun acquire(context: Context) {
        if (users++ > 0) return
        listener = object : OrientationEventListener(context.applicationContext) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val off = abs(((o - degrees + 540) % 360) - 180)
                if (off > 60) degrees = ((o + 45) / 90 * 90) % 360
            }
        }.also { if (it.canDetectOrientation()) it.enable() }
    }

    @Synchronized
    fun release() {
        if (--users > 0) return
        users = 0
        listener?.disable()
        listener = null
    }
}
