package me.phie.tawc.shortcuts

import me.phie.tawc.notify.KeyTyper

/**
 * Where a program's keys go. They come one by one, without a beginning or
 * an end, so a pause tells one sequence from the next: a new one goes to
 * the window used last, and stays with it. When that loses the keyboard
 * the rest of the sequence is refused: half a password must not go on in
 * another window, nor in the same one later. One thread; the clock is
 * passed in.
 */
internal class TypingRun(
    private val clock: () -> Long,
    /** The window used last that isn't the typing program's own. */
    private val choose: () -> TypeTarget?,
    /** Brings it to the front if needed; whether it has the keyboard then. */
    private val settle: (TypeTarget) -> Boolean,
) {
    private var target: TypeTarget? = null
    private var refused: Refusal? = null
    private var lastAt: Long? = null
    /** Modifiers and the like: the program may stop at an error without releasing them. */
    private val down = LinkedHashSet<KeyTyper.Key>()

    /** Null: done. */
    fun key(key: KeyTyper.Key, pressed: Boolean): Refusal? {
        if (!pressed) {
            if (down.remove(key)) target?.key(key, false)
            return null
        }
        val pause = lastAt?.let { clock() - it }
        val new = target == null && refused == null || pause == null || pause > if (refused != null) QUIET_MS else PAUSE_MS
        if (new) begin() else if (refused == null && target?.isFocused != true) refuse(Refusal.NOT_IN_FRONT)
        val why = refused ?: target?.key(key, true)
        if (why == null) down += key else refuse(why)
        lastAt = clock()
        return why
    }

    private fun begin() {
        release()
        refused = null
        val next = choose()
        target = next
        when {
            next == null -> refuse(Refusal.NO_WINDOW)
            !settle(next) -> refuse(Refusal.NOT_IN_FRONT)
        }
    }

    private fun refuse(why: Refusal) {
        release()
        refused = why
    }

    /** Nothing stays held down. */
    fun release() {
        for (key in down) target?.key(key, false)
        down.clear()
    }

    companion object {
        /** Programs pause within a sequence too (KeePassXC's `{DELAY 5000}`): after a longer one it is chosen anew,
         *  which finds the same window if the user is still in it. */
        const val PAUSE_MS = 10_000L
        /** A program that ignores errors has to stop before it may type again. */
        const val QUIET_MS = 1_000L
    }
}
