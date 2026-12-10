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
import me.phie.tawc.launcher.StartFullscreen

/**
 * The `.desktop` editor's pick of how an app's window starts: off (null)
 * or a [StartFullscreen], each row a name over a one-line description,
 * like [pointerEmulationGroup].
 */
fun Context.startFullscreenGroup(
    current: StartFullscreen?,
    onPick: (StartFullscreen?) -> Unit,
): RadioGroup {
    val rowPad = (6 * resources.displayMetrics.density).toInt()
    val choices = listOf(null) + StartFullscreen.entries
    val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
    choices.forEachIndexed { i, mode ->
        val (name, detail) = when (mode) {
            null -> R.string.start_fullscreen_off to R.string.start_fullscreen_off_detail
            StartFullscreen.BARS -> R.string.start_fullscreen_bars to R.string.start_fullscreen_bars_detail
            StartFullscreen.APP -> R.string.start_fullscreen_app to R.string.start_fullscreen_app_detail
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
