package me.phie.tawc

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.Display
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.phie.tawc.battery.WindowScale

/** What the display can switch to at its resolution of now, in mHz. */
internal fun Display.ratesMhz(): List<Int> {
    val now = mode
    val rates = supportedModes
        .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
        .map { it.refreshRate }
    // One mode whose rate varies; these are its steps.
    @Suppress("DEPRECATION")
    val steps = if (Build.VERSION.SDK_INT >= 36 && hasArrSupport()) supportedRefreshRates.toList() else emptyList()
    return (rates + steps).mapNotNull(RefreshRate::usableMhz).distinct()
}

/**
 * What the display itself runs at, in mHz. `refreshRate` is what this app
 * gets of it: a display that ignores the wish for a slower rate leaves out
 * refreshes instead. 0 if unknown: the mode of a display whose rate varies
 * is only its fastest.
 */
internal fun Display.panelMhz(): Int = when {
    Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> 0
    Build.VERSION.SDK_INT >= 36 && hasArrSupport() -> 0
    else -> RefreshRate.usableMhz(mode.refreshRate) ?: 0
}

/**
 * Ask for the display rate [hz] for this window, 0 for none in particular.
 * [surfaceHz] is what a surface in it asks for.
 *
 * Samsung's on-screen keyboard window demands at least 60 Hz, and a slower
 * wish is ignored as long as it is up. Android drops a minimum that is above
 * the maximum, so then the window also names a maximum just below that. When
 * the keyboard appears, a wish for 60 is dropped too, for 120 Hz, unless it
 * is the maximum. That has no public name (notes/rendering.md "Refresh
 * rate"). To be called again when the keyboard comes or goes.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal fun Window.preferDisplayRate(hz: Float, surfaceHz: Float = hz) {
    val wanted = attributes
    wanted.preferredRefreshRate = hz
    val max = when {
        !keyboardShown() || surfaceHz <= 0 -> 0f
        surfaceHz < BELOW_KEYBOARD_HZ -> BELOW_KEYBOARD_HZ
        hz in BELOW_KEYBOARD_HZ..KEYBOARD_HZ -> KEYBOARD_HZ
        else -> 0f
    }
    attributes = if (max == 0f && MAX_RATE !in wanted.toString()) wanted else wanted.withMaxRate(max) ?: wanted
}

internal fun Window.keyboardShown(): Boolean =
    ViewCompat.getRootWindowInsets(decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true

private const val BELOW_KEYBOARD_HZ = 59f
private const val KEYBOARD_HZ = 60.5f
private const val MAX_RATE = "preferredMaxDisplayRefreshRate="

/** Null if this Android has it elsewhere, or not at all. */
private fun WindowManager.LayoutParams.withMaxRate(max: Float): WindowManager.LayoutParams? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    // Values that occur nowhere else mark the two fields before it: the
    // rate and the mode, then come the minimum and the maximum.
    val (rate, mode) = 47.1875f to 0x47aa51c3
    val parcel = Parcel.obtain()
    return try {
        val marked = WindowManager.LayoutParams().also { it.copyFrom(this) }
        marked.preferredRefreshRate = rate
        marked.preferredDisplayModeId = mode
        marked.writeToParcel(parcel, 0)
        val at = (0..parcel.dataSize() - 16 step 4).singleOrNull {
            parcel.setDataPosition(it)
            parcel.readInt() == rate.toRawBits() && parcel.readInt() == mode
        } ?: return null
        parcel.setDataPosition(at)
        parcel.writeFloat(preferredRefreshRate)
        parcel.writeInt(preferredDisplayModeId)
        parcel.setDataPosition(at + 12)
        parcel.writeFloat(max)
        parcel.setDataPosition(0)
        WindowManager.LayoutParams(parcel).takeIf { max == 0f || "$MAX_RATE$max" in it.toString() }
    } catch (_: RuntimeException) {
        null
    } finally {
        parcel.recycle()
    }
}

/**
 * Keeps the display as slow as one of TAWC's own windows allows
 * ([OwnSpeed]). Without a wish a Galaxy S23 stays at 120 Hz even for a still
 * one. [usualIsEnough]: 60 Hz do when it is used, too. For most screens
 * through [TawcActivity].
 */
internal class OwnDisplayRate(
    private val activity: Activity,
    private val usualIsEnough: () -> Boolean,
) : ViewTreeObserver.OnDrawListener, ViewTreeObserver.OnGlobalLayoutListener {
    private val handler = Handler(Looper.getMainLooper())
    private val look = Runnable { look() }
    private var speed: OwnSpeed? = null
    private var keyboard = false

    /** In Hz: the display doesn't get slower. */
    var minRate = ofOpenDistro
        set(value) {
            if (field == value) return
            field = value
            if (speed == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            speed = newSpeed()
            look()
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun newSpeed() = OwnSpeed(RefreshRate.from(minRate, activity.display?.ratesMhz().orEmpty()), SystemClock.uptimeMillis())

    /** The window is in front, without a dialog or the notifications above
     *  it: those would run at its rate. */
    fun inFront(yes: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || yes == (speed != null)) return
        val observer = activity.window.decorView.viewTreeObserver
        if (yes) {
            speed = newSpeed()
            observer.addOnDrawListener(this)
            observer.addOnGlobalLayoutListener(this)
            look()
        } else {
            speed = null
            observer.removeOnDrawListener(this)
            observer.removeOnGlobalLayoutListener(this)
            handler.removeCallbacks(look)
            ask(0f)
        }
    }

    fun input() {
        val speed = speed ?: return
        if (speed.input(SystemClock.uptimeMillis())) look()
    }

    override fun onDraw() {
        // Not from here: a new wish lays the window out.
        if (speed?.drew(SystemClock.uptimeMillis()) == true) handler.post(look)
    }

    override fun onGlobalLayout() {
        if (activity.window.keyboardShown() != keyboard) handler.post(look)
    }

    /** Another tab. */
    fun look() {
        val speed = speed ?: return
        val again = speed.check(SystemClock.uptimeMillis())
        val mhz = if (speed.mhz == 0 && usualIsEnough()) speed.usualMhz else speed.mhz
        ask(mhz / 1000f)
        handler.removeCallbacks(look)
        if (again != null) handler.postDelayed(look, again)
    }

    private fun ask(hz: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val shown = activity.window.keyboardShown()
        if (activity.window.attributes.preferredRefreshRate == hz && shown == keyboard) return
        keyboard = shown
        activity.window.preferDisplayRate(hz)
    }

    companion object {
        /** The open distro's [minRate], for the screens opened from its home. */
        var ofOpenDistro = WindowScale.DEFAULT.minRate
    }
}
