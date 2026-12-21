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
 * A launch whose program has "Show the keyboard at start" ([showAtStart])
 * raises it for any request before the first touch: the field the program
 * focused as it started.
 *
 * Programs whose text input says more (version 2) are not second-guessed:
 * a touch counts when the program asks ([ASKED]) or its caret shows up or
 * moves ([CARET]), and any other touch leaves the keyboard alone.
 *
 * Pure state with the clock passed in, so it is unit-tested. Main thread.
 */
internal class KeyboardGate {
    enum class Settled { NOTHING, SHOW, HIDE }

    /** The compositor wants the keyboard up. */
    var wanted = false
        private set
    /** Which taps may raise it for the current request. */
    private var raise = TAP
    /** We raised it for the current request. */
    private var raised = false
    /** It only stayed up because focus moved with a touch; unless the
     *  program asks, the touch missed its text fields. */
    private var provisional = false
    private var lastTouchMs = NEVER_MS
    private var lastTouchIsMouse = false
    private var loweredMs = NEVER_MS

    /** Requests raise the keyboard until the first touch (the program's
     *  "Show the keyboard at start"). */
    var showAtStart = false

    /** A finger or mouse button went down or up. */
    fun touched(nowMs: Long, mouse: Boolean = false) {
        showAtStart = false
        lastTouchMs = nowMs
        lastTouchIsMouse = mouse
    }

    /** The compositor asks for the keyboard, for a new field or because
     *  [raise] changed. True: show it now. */
    fun requested(nowMs: Long, raise: Int = TAP): Boolean {
        wanted = true
        if (showAtStart && raise != NEVER) {
            if (raise == TAP || raise == CLICK) this.raise = raise
            raised = true
            provisional = false
            return true
        }
        if (raise == ASKED) {
            raised = true
            provisional = false
            return true
        }
        val afterTouch = nowMs - lastTouchMs <= AFTER_TOUCH_MS
        if (raise == CARET) {
            if (afterTouch) {
                raised = true
                provisional = false
            }
            return raised
        }
        this.raise = raise
        if (afterTouch && tapCounts()) {
            raised = true
        } else if (!raised && raise != NEVER && nowMs - loweredMs <= CONTINUITY_MS) {
            raised = true
            provisional = afterTouch
        }
        return raised
    }

    /** The compositor no longer wants the keyboard. */
    fun withdrawn(nowMs: Long) {
        if (raised) loweredMs = nowMs
        wanted = false
        raised = false
        provisional = false
    }

    /** [SETTLE_MS] after a tap. SHOW also after the user closed the
     *  keyboard by hand, which nobody reports. */
    fun tapSettled(): Settled = when {
        wanted && tapCounts() -> {
            raised = true
            Settled.SHOW
        }
        provisional -> {
            raised = false
            provisional = false
            Settled.HIDE
        }
        else -> Settled.NOTHING
    }

    private fun tapCounts() = raise == TAP || (raise == CLICK && lastTouchIsMouse)

    companion object {
        // The compositor's KeyboardRaise (text_input.rs).
        /** Any tap or click raises it. */
        const val TAP = 0
        /** A mouse click does; a touch has to be followed by one of the moments below. */
        const val CLICK = 1
        /** No tap does: no text field is in sight. */
        const val NEVER = 2
        /** A moment: the program asks for it. */
        const val ASKED = 3
        /** A moment: the caret showed up or moved. */
        const val CARET = 4

        const val AFTER_TOUCH_MS = 600L
        const val CONTINUITY_MS = 500L
        const val SETTLE_MS = 250L
        private const val NEVER_MS = Long.MIN_VALUE / 2
    }
}
