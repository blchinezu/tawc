package me.phie.tawc.compositor

import android.view.KeyCharacterMap
import android.view.KeyEvent
import me.phie.tawc.shortcuts.KeyCombo

/**
 * Text as key presses, for the keyboard button's key mode
 * (notes/text-input.md "Keyboard button"): when no text field takes the
 * on-screen keyboard's text, each character goes to the window as the
 * keys that type it. Android's own US map ([KeyCharacterMap.VIRTUAL_KEYBOARD])
 * names the keys, and the key path maps Android keys to Linux ones by
 * position on TAWC's US layout, so every printable ASCII character works;
 * others (accents, emoji) have no keys there and are dropped.
 */
internal object KeyPresses {
    private val map: KeyCharacterMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    /** The key that types [codePoint], with its Shift; null if none does. */
    fun comboOf(codePoint: Int): KeyCombo? {
        if (codePoint !in 0x20..0x7e) return null
        return map.getEvents(charArrayOf(codePoint.toChar()))
            ?.lastOrNull { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) }?.let(KeyCombo::of)
    }

    fun type(text: CharSequence) {
        for (ch in text) {
            if (ch == '\n') {
                NativeBridge.nativeSendKeyEvent(KeyEvent.KEYCODE_ENTER)
                continue
            }
            // Modifier presses come as events of their own.
            val events = map.getEvents(charArrayOf(ch)) ?: continue
            for (e in events) {
                when (e.action) {
                    KeyEvent.ACTION_DOWN -> NativeBridge.nativeSendKeyState(e.keyCode, true)
                    KeyEvent.ACTION_UP -> NativeBridge.nativeSendKeyState(e.keyCode, false)
                }
            }
        }
    }
}
