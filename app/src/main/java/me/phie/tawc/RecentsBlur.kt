package me.phie.tawc

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers a window with a blurred copy of itself when it is left, so that the
 * recent apps show that: Android has no option for it and takes its picture of
 * whatever the window shows (notes/battery.md "Blur in recent apps").
 */
internal class RecentsBlur(
    private val activity: Activity,
    /** What the cover fills. */
    private val container: () -> ViewGroup,
    /** Where the content is, if not in the Activity's own window. */
    private val surface: () -> SurfaceView? = { null },
) : Application.ActivityLifecycleCallbacks {
    private val handler = Handler(Looper.getMainLooper())
    private var cover: View? = null
    private var started = false
    private var resumed = false
    private var top = false
    private var listening = false
    private var pictureAllowed = true

    var enabled = false
        set(value) {
            if (field == value) return
            field = value
            // Its first use takes a moment.
            if (value) copier
            if (!value) uncover()
            listen()
            allowPicture()
        }

    /** The card stays empty, blurred or not. */
    var noPicture = false
        set(value) {
            field = value
            allowPicture()
        }

    /** The cover is on its way to the screen. */
    private var covered = false

    /** Android may be faster than the cover: until that is drawn there is no
     *  picture, so the card is empty at worst. Before Android 13 it can't be
     *  told, and would show the content. */
    private fun allowPicture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val allow = !noPicture && (!enabled || covered)
        if (allow == pictureAllowed) return
        pictureAllowed = allow
        activity.setRecentsScreenshotEnabled(allow)
    }

    init {
        activity.registerActivityLifecycleCallbacks(this)
    }

    /** `onTopResumedActivityChanged`: a sign that the window is left up to a
     *  second before `onPause`. The notifications don't cause it, but in
     *  split screen a tap on the other half does. */
    fun topResumed(yes: Boolean) {
        top = yes
        if (yes) uncover() else if (!activity.isInMultiWindowMode) cover()
    }

    /** The window became a half of a split screen, so it wasn't left. */
    fun stillShown() {
        if (resumed) uncover()
    }

    /** The first sign of all, for home and the recent apps. Also reaches the
     *  half of a split screen that isn't in front. */
    private val leaving = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra("reason") !in LEAVING) return
            cover()
            handler.removeCallbacks(stayed)
            handler.postDelayed(stayed, STAYED_MS)
        }
    }

    /** The gesture ended where it began, which only the half in front is told. */
    private val stayed = Runnable { if (resumed && (top || activity.isInMultiWindowMode)) uncover() }

    private fun listen() {
        val listen = enabled && started
        if (listen == listening) return
        listening = listen
        if (listen) {
            ContextCompat.registerReceiver(
                activity, leaving, IntentFilter(CLOSE_SYSTEM_DIALOGS), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } else {
            activity.unregisterReceiver(leaving)
        }
    }

    private fun cover() {
        if (!enabled || cover != null || activity.isFinishing || activity.isChangingConfigurations) return
        val into = container()
        if (into.width <= 0 || into.height <= 0 || ownScreenAbove()) return
        cover = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // Without a picture nothing is better than the content.
            setBackgroundColor(Color.DKGRAY)
            setImageBitmap(picture(into)?.let(::blurred))
            // Whoever can touch it is back; the touch goes on to the window.
            setOnTouchListener { _, _ ->
                handler.post(::uncover)
                false
            }
            into.addView(this, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val shown = cover
        into.viewTreeObserver.registerFrameCommitCallback {
            handler.post {
                if (cover !== shown) return@post
                covered = true
                allowPicture()
            }
        }
    }

    private fun uncover() {
        handler.removeCallbacks(stayed)
        val view = cover ?: return
        cover = null
        covered = false
        allowPicture()
        (view.parent as? ViewGroup)?.removeView(view)
    }

    /** Another screen of TAWC opened over this one, in the same card. Not
     *  over a program's window, and asking takes time. */
    private fun ownScreenAbove(): Boolean = surface() == null && !top && runCatching {
        val top = activity.getSystemService(ActivityManager::class.java).appTasks
            .map { it.taskInfo }.firstOrNull { it.taskId == activity.taskId }?.topActivity
        top != null && top.packageName == activity.packageName && top.className != activity.javaClass.name
    }.getOrDefault(false)

    /** The content of [into], smaller; null if there is none. Waits for it:
     *  Android goes on without the window soon. */
    private fun picture(into: ViewGroup): Bitmap? {
        val at = IntArray(2).also(into::getLocationInWindow)
        val area = Rect(
            at[0] + into.paddingLeft, at[1] + into.paddingTop,
            at[0] + into.width - into.paddingRight, at[1] + into.height - into.paddingBottom,
        )
        if (area.isEmpty) return null
        val picture = Bitmap.createBitmap(part(area.width(), FIRST), part(area.height(), FIRST), Bitmap.Config.ARGB_8888)
        val result = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
        val done = CountDownLatch(1)
        val copied = PixelCopy.OnPixelCopyFinishedListener {
            result.set(it)
            done.countDown()
        }
        return try {
            val view = surface()
            if (view != null) {
                PixelCopy.request(view, picture, copied, copier)
            } else {
                PixelCopy.request(activity.window, area, picture, copied, copier)
            }
            picture.takeIf { done.await(COPY_WAIT_MS, TimeUnit.MILLISECONDS) && result.get() == PixelCopy.SUCCESS }
        } catch (_: IllegalArgumentException) {
            // Nothing drawn yet.
            null
        }
    }

    /** Halved until a pixel is wider than a letter, then doubled again: that
     *  smooths it, and Android only has to do the last steps. */
    private fun blurred(picture: Bitmap): Bitmap {
        val halvings = halvings(LETTER_DP * activity.resources.displayMetrics.density)
        val steps = (1..halvings) + (halvings - 1 downTo 1)
        return steps.fold(picture) { from, step ->
            Bitmap.createScaledBitmap(from, part(picture.width, 1 shl step), part(picture.height, 1 shl step), true)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        started = true
        listen()
    }

    override fun onActivityResumed(activity: Activity) {
        resumed = true
        uncover()
    }

    override fun onActivityPaused(activity: Activity) {
        resumed = false
        cover()
    }

    override fun onActivityStopped(activity: Activity) {
        started = false
        listen()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        private const val CLOSE_SYSTEM_DIALOGS = "android.intent.action.CLOSE_SYSTEM_DIALOGS"
        private val LEAVING = setOf("recentapps", "homekey")
        private const val STAYED_MS = 3000L
        private const val COPY_WAIT_MS = 100L

        /** Screen pixels per pixel of the copy, each way. */
        private const val FIRST = 4
        private const val LETTER_DP = 16

        private val copier by lazy { Handler(HandlerThread("tawc-recents-blur").apply { start() }.looper) }

        private fun part(size: Int, of: Int) = (size / of).coerceAtLeast(1)

        /** How often the copy is halved until a pixel covers [letter] screen pixels. */
        fun halvings(letter: Float): Int = generateSequence(1) { it + 1 }.first { (FIRST shl it) >= letter }
    }
}
