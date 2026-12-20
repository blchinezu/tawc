package me.phie.tawc.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.style.RelativeSizeSpan
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.text.inSpans
import me.phie.tawc.R
import me.phie.tawc.launcher.KeyboardButtonMode

/**
 * The `.desktop` editor's pick of the floating keyboard button: automatic
 * (null) or a [KeyboardButtonMode], each row a name over a one-line
 * description, like [startFullscreenGroup].
 */
fun Context.keyboardButtonGroup(
    current: KeyboardButtonMode?,
    onPick: (KeyboardButtonMode?) -> Unit,
): RadioGroup {
    val rowPad = (6 * resources.displayMetrics.density).toInt()
    val choices = listOf(null) + KeyboardButtonMode.entries
    val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
    choices.forEachIndexed { i, mode ->
        val (name, detail) = when (mode) {
            null -> R.string.keyboard_button_auto to R.string.keyboard_button_auto_detail
            KeyboardButtonMode.ALWAYS -> R.string.keyboard_button_always to R.string.keyboard_button_always_detail
            KeyboardButtonMode.NEVER -> R.string.keyboard_button_never to R.string.keyboard_button_never_detail
        }
        group.addView(
            RadioButton(this).apply {
                // RadioGroup reports 0 for "nothing checked".
                id = i + 1
                text = SpannableStringBuilder()
                    .append(getString(name))
                    .append('\n')
                    .inSpans(RelativeSizeSpan(0.85f)) { append(getString(detail)) }
                textSize = 15f
                isChecked = mode == current
                setPadding(0, rowPad, 0, rowPad)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
    }
    group.setOnCheckedChangeListener { _, checkedId ->
        if (checkedId in 1..choices.size) onPick(choices[checkedId - 1])
    }
    return group
}
