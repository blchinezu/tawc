package me.phie.tawc.launcher

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.ui.verticalLp

/**
 * Name and background color of [entry]'s icon on Android's home screen,
 * with a preview in the shape this device gives icons. [present]: the icon
 * it has there already.
 */
internal class PinDialog(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val entry: LauncherEntry,
    private val present: EntryShortcuts.Pin?,
    private val onChosen: (EntryShortcuts.Pin) -> Unit,
) {
    private val density = activity.resources.displayMetrics.density
    private val ownName = entry.name.ifEmpty { entry.id }
    private val start = present ?: EntryShortcuts.Pin(ownName)
    private val preview = ImageView(activity).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val swatches = COLORS.map { row -> row.map(::swatch) }
    private val name = EditText(activity).apply {
        setText(start.name)
        setSelectAllOnFocus(true)
        hint = activity.getString(R.string.shortcut_pin_name_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        isSingleLine = true
    }
    private val color = EditText(activity).apply {
        setText(EntryShortcuts.colorText(start.background))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        contentDescription = activity.getString(R.string.shortcut_pin_background)
        isSingleLine = true
        doAfterTextChanged { colorChanged() }
    }
    private var drawing: Job? = null
    private lateinit var dialog: AlertDialog

    fun show() {
        val pad = dp(20)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(4), pad, 0)
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(preview, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(16) })
                addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12)))
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(activity).apply { setText(R.string.shortcut_pin_background) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(color, LinearLayout.LayoutParams(dp(112), WRAP_CONTENT))
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(4)))
            for (row in swatches) {
                addView(LinearLayout(activity).apply {
                    for (view in row) addView(view, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) })
                }, verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(8)))
            }
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.launcher_action_add_home)
            .apply { if (present != null) setMessage(R.string.shortcut_pin_exists) }
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton(if (present == null) R.string.shortcut_pin_add else R.string.shortcut_pin_change) { _, _ ->
                val background = EntryShortcuts.parseColor(color.text.toString()) ?: start.background
                onChosen(EntryShortcuts.Pin(name.text.toString().trim().ifEmpty { ownName }, background))
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        name.requestFocus()
        colorChanged()
    }

    private fun colorChanged() {
        val chosen = EntryShortcuts.parseColor(color.text.toString())
        color.error = if (chosen == null) activity.getString(R.string.shortcut_pin_background_invalid) else null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = chosen != null
        for (view in swatches.flatten()) mark(view, view.tag == chosen)
        if (chosen == null) return
        drawing?.cancel()
        drawing = scope.launch {
            val icon = withContext(Dispatchers.IO) { EntryShortcuts.pinIcon(activity, entry, chosen) }
            preview.setImageDrawable(icon.loadDrawable(activity))
        }
    }

    private fun swatch(value: Int) = View(activity).apply {
        tag = value
        contentDescription = EntryShortcuts.colorText(value)
        setOnClickListener { color.setText(EntryShortcuts.colorText(value)) }
    }

    private fun mark(swatch: View, chosen: Boolean) {
        swatch.isSelected = chosen
        swatch.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(swatch.tag as Int)
            // The thin line keeps black and white apart from the dialog.
            if (chosen) setStroke(dp(3), activity.getColor(R.color.tawc_accent)) else setStroke(dp(1), OUTLINE)
        }
    }

    private fun dp(value: Int) = (value * density).toInt()

    private companion object {
        const val OUTLINE = 0x80808080.toInt()

        /** Any other can be typed. */
        val COLORS = listOf(
            listOf(0x000000, 0x303030, 0x808080, 0xF2F2F2, 0xFFFFFF, 0x5D4037),
            listOf(0xC62828, 0xEF6C00, 0xF9A825, 0x2E7D32, 0x1565C0, 0x6A1B9A),
        ).map { row -> row.map { it or 0xFF000000.toInt() } }
    }
}
