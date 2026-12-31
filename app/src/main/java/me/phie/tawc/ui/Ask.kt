package me.phie.tawc.ui

import android.content.Context
import android.content.DialogInterface
import android.graphics.drawable.Drawable
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.phie.tawc.R

/** A question with two answers; [danger]: [yes] can't be undone. [more] is shown below the text. */
fun Context.ask(title: CharSequence, text: CharSequence?, yesLabel: CharSequence, danger: Boolean = false, no: CharSequence? = null, more: View? = null, yes: () -> Unit): AlertDialog {
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setMessage(text)
        .apply { if (more != null) setView(more) }
        .setPositiveButton(yesLabel) { _, _ -> yes() }
        .setNegativeButton(no ?: getString(R.string.action_cancel), null)
        .show()
    dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(if (danger) look.bad else look.accentText)
    dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.setTextColor(look.muted)
    return dialog
}

/** Something to know, with nothing to decide. */
fun Context.tell(title: CharSequence?, text: CharSequence): AlertDialog {
    val dialog = MaterialAlertDialogBuilder(this).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
    dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setTextColor(look.accentText)
    return dialog
}

/** A sheet with [options] (a name and maybe a line about it) of which [on] is picked; a tap picks another and closes it. */
fun Context.pick(title: CharSequence, sub: CharSequence?, options: List<Pair<CharSequence, CharSequence?>>, on: Int, onPick: (Int) -> Unit): Sheet {
    val sheet = Sheet(this, title, sub)
    val rows = ArrayList<Row>()
    options.forEachIndexed { i, (name, detail) ->
        rows += radioRow(name, detail, i == on) {
            rows.pickOnly(rows[i])
            if (i != on) onPick(i)
            sheet.close()
        }
    }
    sheet.add(group(*rows.toTypedArray()), if (sub == null) 12 else 6)
    return sheet.show()
}

/** A line to type in, in the look of a card. */
fun Context.input(value: String, hint: CharSequence? = null, type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS): EditText =
    EditText(this).apply { asInput(value, hint, type) }

/** What a field to type in is drawn on. */
fun Context.inputShape(): Drawable = shape(look.card, 16f, 16f, look.edge).also { it.setStroke(dp(1).coerceAtLeast(1), look.line) }

fun EditText.asInput(value: String, hint: CharSequence?, type: Int) {
    this.hint = hint
    look(16f, look.ink)
    setHintTextColor(look.muted)
    background = context.inputShape()
    setPadding(dp(16), dp(14), dp(16), dp(14))
    inputType = type
    imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
    if (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) setSingleLine()
    setText(value)
    setSelection(text.length)
}

/** A sheet to type something in. [check] gives what is wrong with it, or null; [save] gets what was typed. */
fun Context.type(
    title: CharSequence, sub: CharSequence?, value: String, hint: CharSequence? = null,
    type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
    field: EditText? = null, check: (String) -> CharSequence? = { null }, save: (String) -> Unit,
): Sheet {
    val sheet = Sheet(this, title, sub)
    val edit = field?.apply { asInput(value, hint, type) } ?: input(value, hint, type)
    val wrong = note("", look.bad, 13.5f).apply {
        setPadding(dp(6), dp(6), dp(6), 0)
        visibility = View.GONE
    }
    fun done() {
        val text = if (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) edit.text.toString().trim() else edit.text.toString()
        val why = check(text)
        wrong.text = why
        wrong.visibility = if (why == null) View.GONE else View.VISIBLE
        if (why != null) return
        save(text)
        sheet.close()
    }
    edit.setOnEditorActionListener { _, action, _ ->
        if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
        done()
        true
    }
    sheet.add(edit, 8).add(wrong).add(button(getString(R.string.action_save), ButtonKind.MAIN) { done() }, 16)
    sheet.show()
    edit.requestFocus()
    edit.postDelayed({
        edit.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(edit, 0)
    }, 150)
    return sheet
}
