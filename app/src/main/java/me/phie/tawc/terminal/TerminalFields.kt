package me.phie.tawc.terminal

import android.content.Context
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import me.phie.tawc.R
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.ChoiceDropdown.Item
import me.phie.tawc.ui.verticalLp

/**
 * [TerminalChoices] in the tile editor. For the Terminal tile, which all
 * others follow ([above] null), checkboxes; for the others a third choice,
 * "Terminal default", with what that is in [above].
 */
internal class TerminalFields(
    private val context: Context,
    choices: TerminalChoices?,
    private val above: TerminalLook?,
    /** It has a say in what happens at its end; a program's output stays until a key is pressed anyway. */
    ends: Boolean,
    private val changed: () -> Unit,
) {
    private var value = choices ?: TerminalChoices()
    private val pad = (16 * context.resources.displayMetrics.density).toInt()

    val choices: TerminalChoices? get() = value.takeUnless { it.isEmpty }

    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        val default = TerminalLook()
        if (above == null) {
            check(R.string.term_keys_bar_show, value.keysBar, default.keysBar) { value.copy(keysBar = it) }
            check(R.string.term_hide_bars, value.hideBars, default.hideBars) { value.copy(hideBars = it) }
            check(R.string.editor_keep_screen_on, value.keepScreenOn, default.keepScreenOn) { value.copy(keepScreenOn = it) }
            check(R.string.term_keep_open, value.keepOpen, default.keepOpen) { value.copy(keepOpen = it) }
        } else {
            choice(R.string.term_keys_bar, R.string.term_shown, R.string.term_hidden, value.keysBar, above.keysBar) { value.copy(keysBar = it) }
            // Asked the other way round: whether they are shown.
            choice(R.string.term_android_bars, R.string.term_shown, R.string.term_hidden, value.hideBars?.not(), !above.hideBars) {
                value.copy(hideBars = it?.not())
            }
            choice(R.string.editor_keep_screen_on, R.string.battery_on, R.string.battery_off, value.keepScreenOn, above.keepScreenOn) {
                value.copy(keepScreenOn = it)
            }
            if (ends) {
                choice(R.string.term_at_end, R.string.term_stays, R.string.term_closes, value.keepOpen, above.keepOpen) { value.copy(keepOpen = it) }
            }
        }
    }

    private fun set(new: TerminalChoices) {
        value = new
        changed()
    }

    private fun check(title: Int, chosen: Boolean?, default: Boolean, change: (Boolean?) -> TerminalChoices) {
        view.addView(
            CheckBox(context).apply {
                setText(title)
                isChecked = chosen ?: default
                // The default is no choice: it follows a new one.
                setOnCheckedChangeListener { _, on -> set(change(on.takeIf { it != default })) }
            },
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2),
        )
    }

    private fun choice(title: Int, yes: Int, no: Int, chosen: Boolean?, default: Boolean, change: (Boolean?) -> TerminalChoices) {
        view.addView(TextView(context).apply { setText(title); textSize = 14f }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        fun name(on: Boolean) = context.getString(if (on) yes else no)
        val items = listOf<Item<Boolean?>>(
            Item(null, context.getString(R.string.term_default, name(default))), Item(true, name(true)), Item(false, name(false)),
        )
        view.addView(
            ChoiceDropdown(context, items, chosen) { set(change(it)) }.view,
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2),
        )
    }
}
