package me.phie.tawc.shortcuts

import android.view.KeyEvent

/**
 * A key with the modifiers held: `Ctrl+Alt+A`. [key] is Android's key code,
 * which names a place on the keyboard, the same for physical and on-screen
 * ones. Pure.
 */
internal data class KeyCombo(
    val key: Int,
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
    val meta: Boolean = false,
) {
    /** Not a key that is needed for typing, or one that Android keeps for itself. */
    val isUsable: Boolean get() = key in NAMES && (ctrl || alt || meta || key in FUNCTION)

    /** Its names on desktops, in every language. */
    val text: String get() = listOfNotNull(
        "Ctrl".takeIf { ctrl }, "Alt".takeIf { alt }, "Shift".takeIf { shift }, "Super".takeIf { meta }, NAMES[key] ?: "?",
    ).joinToString("+")

    companion object {
        private val FUNCTION = KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12

        private val NAMES: Map<Int, String> = HashMap<Int, String>().apply {
            for (c in 'A'..'Z') put(KeyEvent.KEYCODE_A + (c - 'A'), "$c")
            for (c in '0'..'9') put(KeyEvent.KEYCODE_0 + (c - '0'), "$c")
            for (n in 1..12) put(KeyEvent.KEYCODE_F1 + n - 1, "F$n")
            for (n in 0..9) put(KeyEvent.KEYCODE_NUMPAD_0 + n, "Num $n")
            put(KeyEvent.KEYCODE_SPACE, "Space")
            put(KeyEvent.KEYCODE_ENTER, "Enter")
            put(KeyEvent.KEYCODE_TAB, "Tab")
            put(KeyEvent.KEYCODE_ESCAPE, "Esc")
            put(KeyEvent.KEYCODE_DEL, "Backspace")
            put(KeyEvent.KEYCODE_FORWARD_DEL, "Delete")
            put(KeyEvent.KEYCODE_INSERT, "Insert")
            put(KeyEvent.KEYCODE_MOVE_HOME, "Home")
            put(KeyEvent.KEYCODE_MOVE_END, "End")
            put(KeyEvent.KEYCODE_PAGE_UP, "Page Up")
            put(KeyEvent.KEYCODE_PAGE_DOWN, "Page Down")
            put(KeyEvent.KEYCODE_DPAD_UP, "Up")
            put(KeyEvent.KEYCODE_DPAD_DOWN, "Down")
            put(KeyEvent.KEYCODE_DPAD_LEFT, "Left")
            put(KeyEvent.KEYCODE_DPAD_RIGHT, "Right")
            put(KeyEvent.KEYCODE_GRAVE, "`")
            put(KeyEvent.KEYCODE_MINUS, "-")
            put(KeyEvent.KEYCODE_EQUALS, "=")
            put(KeyEvent.KEYCODE_LEFT_BRACKET, "[")
            put(KeyEvent.KEYCODE_RIGHT_BRACKET, "]")
            put(KeyEvent.KEYCODE_BACKSLASH, "\\")
            put(KeyEvent.KEYCODE_SEMICOLON, ";")
            put(KeyEvent.KEYCODE_APOSTROPHE, "'")
            put(KeyEvent.KEYCODE_COMMA, ",")
            put(KeyEvent.KEYCODE_PERIOD, ".")
            put(KeyEvent.KEYCODE_SLASH, "/")
        }

        /** The names of `preferred_trigger` that aren't those of [NAMES]. */
        private val SYMBOLS = mapOf(
            "Return" to KeyEvent.KEYCODE_ENTER, "Escape" to KeyEvent.KEYCODE_ESCAPE, "space" to KeyEvent.KEYCODE_SPACE,
            "Prior" to KeyEvent.KEYCODE_PAGE_UP, "Next" to KeyEvent.KEYCODE_PAGE_DOWN,
            "Page_Up" to KeyEvent.KEYCODE_PAGE_UP, "Page_Down" to KeyEvent.KEYCODE_PAGE_DOWN,
            "grave" to KeyEvent.KEYCODE_GRAVE, "minus" to KeyEvent.KEYCODE_MINUS, "equal" to KeyEvent.KEYCODE_EQUALS,
            "bracketleft" to KeyEvent.KEYCODE_LEFT_BRACKET, "bracketright" to KeyEvent.KEYCODE_RIGHT_BRACKET,
            "backslash" to KeyEvent.KEYCODE_BACKSLASH, "semicolon" to KeyEvent.KEYCODE_SEMICOLON,
            "apostrophe" to KeyEvent.KEYCODE_APOSTROPHE, "comma" to KeyEvent.KEYCODE_COMMA,
            "period" to KeyEvent.KEYCODE_PERIOD, "slash" to KeyEvent.KEYCODE_SLASH,
        )

        fun of(event: KeyEvent) = KeyCombo(
            event.keyCode, event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, event.isMetaPressed,
        )

        /** What a program proposes, as `CTRL+ALT+a` (the XDG shortcuts notation); null if it isn't usable here. */
        fun parse(trigger: String): KeyCombo? {
            val parts = trigger.split('+')
            val mods = parts.dropLast(1).map { it.trim().uppercase() }
            if (mods.any { it !in setOf("CTRL", "ALT", "SHIFT", "LOGO", "SUPER", "META") }) return null
            val name = parts.last().trim()
            val key = SYMBOLS[name] ?: NAMES.entries.firstOrNull { it.value.equals(name, ignoreCase = true) }?.key ?: return null
            return KeyCombo(
                key, "CTRL" in mods, "ALT" in mods, "SHIFT" in mods, mods.any { it in setOf("LOGO", "SUPER", "META") },
            ).takeIf { it.isUsable }
        }
    }
}
