package me.phie.tawc.shortcuts

import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.google.android.material.textfield.TextInputEditText

/** Shows a [KeyCombo] and takes the next one that is pressed, on a physical keyboard or on the on-screen one. */
internal class KeyComboField(context: Context) : TextInputEditText(context) {
    var onCombo: (KeyCombo) -> Unit = {}

    var combo: KeyCombo? = null
        set(value) {
            field = value
            setText(value?.text.orEmpty())
        }

    init {
        // Keys instead of text, and no cursor or menu to edit it.
        keyListener = null
        isCursorVisible = false
        isLongClickable = false
        setTextIsSelectable(false)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    /** With [EditorInfo.TYPE_NULL] Android would keep the on-screen keyboard away. */
    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = EditorInfo.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        // Not an editor: what the keyboard types comes as keys.
        return BaseInputConnection(this, false)
    }

    /** Before the on-screen keyboard's own keys for a physical one. */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean = take(event) || super.onKeyPreIme(keyCode, event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = take(event) || super.onKeyDown(keyCode, event)

    private fun take(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val new = KeyCombo.of(event).takeIf { it.isUsable } ?: return false
        if (event.repeatCount == 0) {
            combo = new
            onCombo(new)
        }
        return true
    }
}
