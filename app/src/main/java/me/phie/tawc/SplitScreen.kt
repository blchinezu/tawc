package me.phie.tawc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.phie.tawc.ui.DialogHostActivity
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * TAWC's windows side by side in Android's split screen (notes/multi-activity.md
 * "Split screen"). Android's own menu pairs apps, not windows, so TAWC puts
 * the second one there itself: Android opens a window in the half of the
 * Activity that starts it, and over both halves if none does.
 */
internal object SplitScreen {
    private const val TAG = "tawc"

    /** A prompt that was answered is gone much sooner. */
    private const val HOME_BACK_MS = 2_000L

    enum class Offer { ENTER, OTHER_HALF }

    private val main = Handler(Looper.getMainLooper())

    /** The TAWC screen or window last used, until it leaves the screen. */
    @Volatile private var used: WeakReference<Activity>? = null

    /** The windows on the screen. */
    private val shown: MutableSet<Activity> = Collections.newSetFromMap(ConcurrentHashMap())

    // Main thread.
    private var home: WeakReference<MainActivity>? = null
    private var homeInFront = false
    private var waiting: Runnable? = null

    // --- What Android and Screens report ---

    fun used(activity: Activity) {
        if (used?.get() !== activity) used = WeakReference(activity)
    }

    fun started(activity: Activity) {
        shown += activity
    }

    fun resumed(activity: Activity) {
        if (activity !is MainActivity) return
        home = WeakReference(activity)
        homeInFront = true
        waiting?.let(main::post)
    }

    fun paused(activity: Activity) {
        if (activity === home?.get()) homeInFront = false
    }

    fun stopped(activity: Activity) {
        shown -= activity
        if (used?.get() === activity) used = null
    }

    // --- Where windows open ---

    /** The window opened with [uri] is on the screen, focused or not. */
    fun isShown(uri: Uri): Boolean = shown.any { it.intent?.data == uri }

    /** The screen or window in use, if it is one half of a split screen: what it opens belongs there. */
    fun half(): Activity? = used?.get()?.takeIf { !it.isDestroyed && isHalf(it) }

    /** The screen or window in use, for a question that belongs to it; null if none is shown. */
    fun front(): Activity? {
        fun fits(a: Activity) = a in shown && !a.isFinishing && !a.isDestroyed && a !is DialogHostActivity
        return used?.get()?.takeIf(::fits) ?: shown.firstOrNull(::fits)
    }

    /** How [activity], TAWC's home, can open a window beside itself; null if it can't. */
    fun offer(activity: Activity): Offer? = when {
        Screens.of(activity).external -> null
        isHalf(activity) -> Offer.OTHER_HALF
        activity.isInMultiWindowMode -> null
        // Before that Android only takes it with a split screen open.
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2 -> Offer.ENTER
        else -> null
    }

    /**
     * Start [intent] in the half beside TAWC's home, which opens the split
     * screen if there is none. Android gives the first half to what is in
     * front, so a prompt over the home goes first. Any thread.
     */
    fun startBeside(context: Context, intent: Intent) {
        main.post {
            val go = object : Runnable {
                override fun run() {
                    if (waiting !== this) return
                    waiting = null
                    main.removeCallbacks(this)
                    val from = home?.get()?.takeIf { homeInFront } ?: return Screens.start(context, intent)
                    runCatching { from.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)) }.onFailure {
                        Log.w(TAG, "opening a window beside the home: $it")
                        Screens.start(context, intent)
                    }
                }
            }
            waiting?.run()
            waiting = go
            if (homeInFront) go.run() else main.postDelayed(go, HOME_BACK_MS)
        }
    }

    private fun isHalf(activity: Activity): Boolean =
        activity.isInMultiWindowMode && isHalf(activity.resources.configuration.toString())

    /**
     * Not a floating window ("freeform"). Android has no call for it, only
     * this text. The size doesn't tell: a taskbar makes halves smaller both
     * ways, too.
     */
    fun isHalf(configuration: String): Boolean = "mWindowingMode=multi-window" in configuration
}
