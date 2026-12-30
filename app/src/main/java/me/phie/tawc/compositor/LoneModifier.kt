package me.phie.tawc.compositor

/**
 * Tells a Ctrl, Alt or Shift tapped by itself on the on-screen keyboard from
 * one held for another key. The other key brings its modifiers along, so
 * sending this one too would tap it first, and Alt opens the menu of many
 * programs. One thread; pure.
 */
internal class LoneModifier {
    private var held = NONE

    fun down(key: Int) {
        held = if (held == NONE) key else NOT_ALONE
    }

    /** Whether [key] was tapped by itself. */
    fun up(key: Int): Boolean {
        val alone = held == key
        held = NONE
        return alone
    }

    /** Another key went down. */
    fun other() {
        if (held != NONE) held = NOT_ALONE
    }

    private companion object {
        const val NONE = 0
        const val NOT_ALONE = -1
    }
}
