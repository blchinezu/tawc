package me.phie.tawc.compositor

/**
 * When the soft keyboard may come up for one [CompositorActivity]
 * (notes/text-input.md, "The keyboard waits for a tap").
 *
 * The compositor asks for the keyboard whenever a focused text field is
 * enabled, which programs also do by themselves: Firefox focuses its
 * address bar at start, a page focuses its search box. The keyboard
 * taking half the screen then is a surprise, so a request only raises it
 * when the user is behind it:
 *
 * - it comes within [AFTER_TOUCH_MS] of a touch or click (the tap focused
 *   the field);
 * - it comes within [CONTINUITY_MS] of the keyboard going down (the
 *   program moved between fields while the user types);
 * - or the user taps while it stands, and it still stands [SETTLE_MS]
 *   later (the tap did not move focus away from the field).
 *
 * Pure state with the clock passed in, so it is unit-tested. Main thread.
 */
internal class KeyboardGate {
    /** The compositor wants the keyboard up. */
    var wanted = false
        private set
    /** We raised it for the current request. */
    private var raised = false
    private var lastTouchMs = NEVER
    private var loweredMs = NEVER

    /** A finger or mouse button went down or up. */
    fun touched(nowMs: Long) {
        lastTouchMs = nowMs
    }

    /** The compositor asks for the keyboard. True: show it now. */
    fun requested(nowMs: Long): Boolean {
        wanted = true
        if (nowMs - lastTouchMs <= AFTER_TOUCH_MS || nowMs - loweredMs <= CONTINUITY_MS) raised = true
        return raised
    }

    /** The compositor no longer wants the keyboard. */
    fun withdrawn(nowMs: Long) {
        if (raised) loweredMs = nowMs
        wanted = false
        raised = false
    }

    /** [SETTLE_MS] after a tap. True: show it now. Also after the user
     *  closed the keyboard by hand, which nobody reports. */
    fun tapSettled(): Boolean {
        if (wanted) raised = true
        return wanted
    }

    companion object {
        const val AFTER_TOUCH_MS = 600L
        const val CONTINUITY_MS = 500L
        const val SETTLE_MS = 250L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
