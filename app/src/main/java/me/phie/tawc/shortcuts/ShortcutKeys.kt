package me.phie.tawc.shortcuts

import android.view.KeyEvent

/** Watches the keys of one window for shortcuts of programs. Main thread. */
internal class ShortcutKeys(private val target: () -> TypeTarget?) {
    /** Keys that are down and that the window never saw. */
    private val taken = HashSet<Int>()

    /** True: [event] isn't for the window. [soft]: from the on-screen keyboard. */
    fun onKey(event: KeyEvent, soft: Boolean = event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0): Boolean = when (event.action) {
        KeyEvent.ACTION_DOWN -> when {
            event.repeatCount > 0 -> event.keyCode in taken
            // Its release may have gone to another window.
            else -> {
                taken -= event.keyCode
                press(KeyCombo.of(event), soft).also { if (it) taken += event.keyCode }
            }
        }
        KeyEvent.ACTION_UP -> taken.remove(event.keyCode).also { if (it) GlobalShortcuts.released(event.keyCode) }
        else -> false
    }

    /** The same for a key that comes without its release. */
    fun press(combo: KeyCombo, soft: Boolean): Boolean {
        if (!combo.isUsable) return false
        return GlobalShortcuts.pressed(target() ?: return false, combo, soft)
    }
}
