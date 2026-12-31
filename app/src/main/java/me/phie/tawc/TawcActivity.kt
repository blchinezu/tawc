package me.phie.tawc

import android.os.Bundle
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity
import me.phie.tawc.ui.Look
import me.phie.tawc.zerotier.ZtLocationAsk
import me.phie.tawc.ui.ThemeMode
import java.util.Collections
import java.util.WeakHashMap

/** A screen of TAWC's own: the display is only at its fastest while it is
 *  used ([OwnDisplayRate], notes/rendering.md "Refresh rate"). */
abstract class TawcActivity : AppCompatActivity() {
    internal val displayRate = OwnDisplayRate(this) { usualRateIsEnough() }

    /** Android's questions about seeing Wi-Fi names. */
    internal val zerotierLocation = ZtLocationAsk(this)

    /** Whether it was made black; light and dark are Android's to change ([ThemeMode.apply]). */
    private var black = false

    /** Its colors. */
    val look: Look by lazy { Look.read(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        black = ThemeMode.isBlack(this)
        if (black) theme.applyStyle(R.style.ThemeOverlay_Tawc_Black, true)
        super.onCreate(savedInstanceState)
        // The first screen may only have turned dark in there, which sets the theme again.
        if (black) theme.applyStyle(R.style.ThemeOverlay_Tawc_Black, true)
        open.add(this)
    }

    override fun onDestroy() {
        open.remove(this)
        super.onDestroy()
    }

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

    companion object {
        private val open: MutableSet<TawcActivity> = Collections.newSetFromMap(WeakHashMap())

        /** Between dark and black Android sees no difference, so the open screens are made again here. Main thread. */
        fun lookChanged() {
            for (a in open.toList()) {
                val wanted = ThemeMode.isBlack(a)
                // From light or to it AppCompat does.
                val dark = Look.read(a).dark
                if (a.black != wanted && dark == ThemeMode.isDark(a) && !a.isFinishing) a.recreate()
            }
        }
    }
}
