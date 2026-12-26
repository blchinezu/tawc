package me.phie.tawc

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

/**
 * Whether this window keeps the screen on while it is visible.
 *
 * Never use `View.keepScreenOn` instead. When a window above closes during
 * such a hold, Android takes the hold for the window's own flag
 * (`ActivityThread.handleResumeActivity` hands the view root's attributes
 * back to it), and no view can end it any more: the screen stays on for good.
 * The window's own flag can always be cleared.
 */
internal var Window.keepsScreenOn: Boolean
    get() = attributes.flags and FLAG_KEEP_SCREEN_ON != 0
    set(on) {
        if (on == keepsScreenOn) return
        if (on) addFlags(FLAG_KEEP_SCREEN_ON) else clearFlags(FLAG_KEEP_SCREEN_ON)
    }
