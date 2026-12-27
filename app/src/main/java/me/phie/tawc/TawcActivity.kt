package me.phie.tawc

import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity

/** A screen of TAWC's own: the display is only at its fastest while it is
 *  used ([OwnDisplayRate], notes/rendering.md "Refresh rate"). */
abstract class TawcActivity : AppCompatActivity() {
    internal val displayRate = OwnDisplayRate(this) { usualRateIsEnough() }

    /** 60 Hz do when it is used, too. */
    protected open fun usualRateIsEnough(): Boolean = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // hasFocus is false, and never true again, when a terminal launch
        // pauses and resumes the activity.
        displayRate.inFront(window.decorView.hasWindowFocus())
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) Screens.used(this)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        Screens.used(this)
        displayRate.input()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        displayRate.input()
        return super.dispatchTouchEvent(event)
    }
}
