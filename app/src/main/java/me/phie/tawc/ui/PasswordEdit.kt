package me.phie.tawc.ui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.Checkable
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * The field for every password in TAWC, one line in a [TextInputLayout] with
 * the eye button. It starts with dots each time it is shown, also after TAWC
 * was left; only the eye shows the text.
 *
 * And passwords come out as they went in: Android's own paste prefers the
 * clipboard's HTML, which merges blanks and can add line breaks, and it
 * silently cuts a single line at 5000 characters unless there is another limit.
 */
class PasswordEdit(context: Context) : TextInputEditText(context) {
    init {
        // Makes it a single line as well.
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(MAX_LENGTH))
    }

    /** Back to dots. */
    fun hide() {
        if (transformationMethod !is PasswordTransformationMethod) {
            val cursor = selectionEnd
            transformationMethod = PasswordTransformationMethod.getInstance()
            if (cursor >= 0) setSelection(cursor)
        }
        // The button notices only its own taps and changes of the text.
        val box = generateSequence(parent) { it.parent }.filterIsInstance<TextInputLayout>().firstOrNull()
        (box?.findViewById<View>(com.google.android.material.R.id.text_input_end_icon) as? Checkable)?.isChecked = false
    }

    /** Android's replaces the dots with the text. */
    override fun setSingleLine(singleLine: Boolean) {
        super.setSingleLine(singleLine)
        hide()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) hide()
    }

    override fun onTextContextMenuItem(id: Int): Boolean =
        super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)

    private companion object {
        /** As in KeePassXC's own field. */
        const val MAX_LENGTH = 32_767
    }
}
