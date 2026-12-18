package me.phie.tawc.share

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import me.phie.tawc.compositor.NativeBridge

/**
 * The Android screen, or the one app the user picked in Android's dialog,
 * as pictures for a share (notes/screen-sharing.md). Android draws it,
 * scaled, into an [ImageReader] whenever it changes; the newest picture
 * goes to the share [attach]ed last, at most 30 times a second.
 *
 * Android can end it at any time (its status bar chip, the lock screen,
 * another app that records): [ended] then runs once, as after [stop].
 */
internal class ScreenCapture(
    context: Context,
    /** See [me.phie.tawc.notify.ScreenShare.key]. */
    val key: String,
    private val projection: MediaProjection,
    private val ended: (ScreenCapture) -> Unit,
) {
    private val thread = HandlerThread("tawc-screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val displays = context.getSystemService(DisplayManager::class.java)

    // Handler thread only, from here on.
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    /** The newest picture, kept until the next: a still screen sends no other. */
    private var picture: Image? = null
    private var token = 0
    private var sentAt = 0L
    private var retryMs = RETRY_MS
    /** [picture] has been sent once, or twice ([REPEAT_MS]). */
    private var sent = 0
    /** Android tells the size of what it captures; until it does, the screen's counts. */
    private var sizeFromAndroid = false
    private var done = false

    /** Set by [open]. */
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set

    private val send = Runnable { sendPicture() }
    private val giveUp = Runnable { finish() }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() = finish()
        override fun onCapturedContentResize(width: Int, height: Int) {
            sizeFromAndroid = true
            resize(width, height)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || sizeFromAndroid) return
            val m = screen()
            resize(m.widthPixels, m.heightPixels)
        }
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
    }

    /** Start capturing, unless it runs already. Throws if Android refuses. */
    fun open() = onThread {
        if (done) error("the capture is over")
        if (display != null) return@onThread
        val m = screen()
        setSize(m.widthPixels, m.heightPixels)
        projection.registerCallback(projectionCallback, handler)
        displays.registerDisplayListener(displayListener, handler)
        val r = newReader()
        reader = r
        display = projection.createVirtualDisplay(
            "TAWC screen share", width, height, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
        ) ?: error("no virtual display")
    }

    /** Send the pictures to share [token] from now on. */
    fun attach(token: Int) {
        handler.post {
            handler.removeCallbacks(giveUp)
            this.token = token
            sent = 0
            retryMs = RETRY_MS
            sendPicture()
        }
    }

    /** Share [token] is over; stop in [ms] unless another one is attached. */
    fun detach(token: Int, ms: Long) {
        handler.post {
            if (this.token != token) return@post
            this.token = 0
            if (ms > 0) handler.postDelayed(giveUp, ms) else finish()
        }
    }

    fun stop() {
        handler.post { finish() }
    }

    private fun finish() {
        if (done) return
        done = true
        handler.removeCallbacksAndMessages(null)
        displays.unregisterDisplayListener(displayListener)
        runCatching { projection.unregisterCallback(projectionCallback) }
        runCatching { display?.release() }
        runCatching { projection.stop() }
        picture?.close()
        picture = null
        reader?.close()
        thread.quitSafely()
        ended(this)
    }

    private fun screen(): DisplayMetrics = DisplayMetrics().also {
        @Suppress("DEPRECATION")
        displays.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(it)
    }

    private fun setSize(w: Int, h: Int) {
        val size = NativeBridge.nativeShareSize(w, h)
        width = (size ushr 32).toInt()
        height = size.toInt()
    }

    private fun newReader(): ImageReader =
        // Three: the picture kept, the one being drawn, the one to come.
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ onPicture(it) }, handler)
        }

    private fun resize(w: Int, h: Int) {
        val d = display ?: return
        if (done || w <= 0 || h <= 0) return
        val (oldW, oldH) = width to height
        setSize(w, h)
        if (width == oldW && height == oldH) return
        val old = reader
        val new = newReader()
        reader = new
        d.resize(width, height, screen().densityDpi)
        d.surface = new.surface
        picture?.close()
        picture = null
        old?.close()
    }

    private fun onPicture(from: ImageReader) {
        if (done || from !== reader) return
        val new = try {
            from.acquireLatestImage()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "share: screen picture: ${e.message}")
            null
        } ?: return
        picture?.close()
        picture = new
        sent = 0
        sendPicture()
    }

    private fun sendPicture() {
        handler.removeCallbacks(send)
        val image = picture ?: return
        if (done || token == 0) return
        val now = SystemClock.uptimeMillis()
        val due = sentAt + if (sent == 0) FRAME_MS else REPEAT_MS
        if (now < due) {
            handler.postDelayed(send, due - now)
            return
        }
        val plane = image.planes[0]
        if (!NativeBridge.nativeShareFrame(token, plane.buffer, plane.rowStride, image.width, image.height)) {
            // Nobody is watching yet, or the stream is changing its size.
            handler.postDelayed(send, retryMs)
            retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
            return
        }
        retryMs = RETRY_MS
        sentAt = now
        // Once more when the screen stays still, in case this one got lost.
        if (++sent < 2) handler.postDelayed(send, REPEAT_MS)
    }

    private fun onThread(block: () -> Unit) {
        val result = java.util.concurrent.CompletableFuture<Unit>()
        handler.post {
            try {
                result.complete(block())
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        result.get(OPEN_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val TAG = "tawc"
        const val FRAME_MS = 33L
        const val REPEAT_MS = 500L
        const val RETRY_MS = 15L
        const val RETRY_MAX_MS = 250L
        const val OPEN_MS = 5_000L
    }
}
