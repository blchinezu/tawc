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
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.R
import me.phie.tawc.install.EnabledGraphicsBackends
import me.phie.tawc.launcher.ZinkGpu

/**
 * Radio group over [EnabledGraphicsBackends.enabled] for Settings' global
 * pick (programs choose theirs with [GraphicsDropdown]). Each row is the
 * backend's name over a one-line description.
 */
fun Context.graphicsBackendGroup(
    current: GraphicsBackend,
    onPick: (GraphicsBackend) -> Unit,
): RadioGroup {
    val rowPad = (6 * resources.displayMetrics.density).toInt()
    val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
    for (backend in EnabledGraphicsBackends.enabled) {
        // Zink only where it can run, unless it's the current pick.
        if (backend == GraphicsBackend.LIBHYBRIS_ZINK && backend != current && !ZinkGpu.supported(this)) continue
        val detail = graphicsBackendDetail(backend)
        group.addView(
            RadioButton(this).apply {
                // Ids are ordinal+1 — RadioGroup reports 0 for "nothing
                // checked" and View.NO_ID is -1.
                id = backend.ordinal + 1
                text = SpannableStringBuilder()
                    .append(graphicsBackendLabel(backend))
                    .append('\n')
                    .inSpans(RelativeSizeSpan(0.85f)) { append(getString(detail)) }
                textSize = 15f
                isChecked = backend == current
                setPadding(0, rowPad, 0, rowPad)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
    }
    group.setOnCheckedChangeListener { _, checkedId ->
        EnabledGraphicsBackends.enabled.firstOrNull { it.ordinal + 1 == checkedId }?.let(onPick)
    }
    return group
}
