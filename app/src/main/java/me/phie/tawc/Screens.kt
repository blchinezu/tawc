package me.phie.tawc

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import me.phie.tawc.compositor.CompositorActivity
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.keepass.KeePassWindow
import me.phie.tawc.lock.LockCover
import java.util.concurrent.ConcurrentHashMap

/** A display, as far as the GUI scale goes. */
data class Screen(
    /** A monitor or TV (DeX), anything but the device's main screen. */
    val external: Boolean,
    /** What [GuiScale.AUTOMATIC] is there. */
    val automatic: Float,
    /** The main screen while a [KeyboardAndMouse] are connected. */
    val desk: Boolean = false,
)

/** The display an Activity is on. */
val Activity.shownOn: Display?
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display
    } else {
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay
    }

/**
 * The displays windows can be on, and which one the user is at: what they
 * open comes up there (notes/multi-activity.md "More than one display").
 */
object Screens {
    private const val TAG = "tawc"
    private var app: Context? = null
    val context: Context? get() = app

    /** The display of the TAWC screen or window last used. */
    @Volatile private var used = Display.DEFAULT_DISPLAY

    /** The display of each window, by activityId. */
    private val windows = ConcurrentHashMap<String, Int>()

    fun init(application: Application) {
        app = application
        // A home screen icon, link or notification comes in through a screen
        // that is gone before it is touched. The others report their use.
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity !is TawcActivity && activity !is CompositorActivity) used(activity)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) = NativeBridge.openMissing(activity)
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private val manager get() = app?.getSystemService(DisplayManager::class.java)

    /** Those of the user, without the ones TAWC or Android make for themselves. */
    private fun all(): List<Display> =
        manager?.displays.orEmpty().filter { it.flags and Display.FLAG_PRIVATE == 0 }

    /** The user is at [activity]'s display. */
    fun used(activity: Activity) {
        used = activity.shownOn?.displayId ?: return
    }

    // --- GUI scale ---

    /** [display] itself, not the window on it: Android gives small windows
     *  another density now and then. */
    private fun screen(display: Display): Screen {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val external = display.displayId != Display.DEFAULT_DISPLAY
        val shortSide = minOf(metrics.widthPixels, metrics.heightPixels)
        return Screen(external, GuiScale.automatic(metrics.densityDpi, shortSide, external), !external && KeyboardAndMouse.connected.value)
    }

    private fun of(displayId: Int): Screen? = manager?.getDisplay(displayId)?.let(::screen)

    fun main(): Screen = of(Display.DEFAULT_DISPLAY) ?: Screen(external = false, Settings.DEFAULT_OUTPUT_SCALE)

    fun of(activity: Activity): Screen = activity.shownOn?.let { of(it.displayId) } ?: main()

    /** Where the next window opens. */
    fun inUse(): Screen = of(used) ?: main()

    /** A connected monitor, the one in use before others. */
    fun external(): Screen? = all().filter { it.displayId != Display.DEFAULT_DISPLAY }
        .let { found -> found.firstOrNull { it.displayId == used } ?: found.firstOrNull() }
        ?.let(::screen)

    // --- Where windows are and open ---

    fun windowOn(activityId: String, activity: Activity) {
        windows[activityId] = activity.shownOn?.displayId ?: return
    }

    fun windowGone(activityId: String) {
        windows.remove(activityId)
        LockCover.forget(activityId)
        KeePassWindow.forget(activityId)
    }

    /** Whether [activityId]'s window is on the display in use; always with
     *  only one display. */
    fun isHere(activityId: String): Boolean = target().let { it == null || windows[activityId] == it }

    /** The display in use, or null to leave it to Android: there is only
     *  one, or that one is gone. */
    private fun target(): Int? {
        val displays = all()
        if (displays.size < 2) return null
        return used.takeIf { id -> displays.any { it.displayId == id } }
    }

    /**
     * Start [intent] on the display in use. Without this Android would leave
     * a task that exists where it is, and guess for a new one.
     */
    fun start(context: Context, intent: Intent) {
        val display = target()
        if (display != null) {
            try {
                context.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle())
                return
            } catch (e: SecurityException) {
                // Not allowed there, or just unplugged.
                Log.w(TAG, "start on display $display: $e")
            }
        }
        context.startActivity(intent)
    }

    /** The card in the recent apps whose window was opened with [uri]. */
    fun task(context: Context, uri: Uri): ActivityManager.AppTask? =
        context.getSystemService(ActivityManager::class.java)?.appTasks
            ?.firstOrNull { runCatching { it.taskInfo.baseIntent.data == uri }.getOrDefault(false) }

    /** Bring the window [id], opened with [uri], to the front on the display
     *  in use; [open] is the intent that opened it. False if it has no card.
     *  Any thread. */
    fun toFront(context: Context, id: String, uri: Uri, open: () -> Intent): Boolean {
        val task = task(context, uri) ?: return false
        if (!isHere(id)) {
            // AppTask can't change displays; starting the document that is
            // open does.
            val intent = open().apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            runCatching { start(context, intent) }
                .onSuccess { return true }
                .onFailure { Log.w(TAG, "moving $id to the display in use: $it") }
        }
        return runCatching { task.moveToFront() }.isSuccess
    }
}
