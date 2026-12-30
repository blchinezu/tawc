package me.phie.tawc.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import me.phie.tawc.GuiScale
import me.phie.tawc.R
import me.phie.tawc.Settings
import kotlin.math.roundToInt

/**
 * A GUI scale to choose ([GuiScale]): a slider, and under it a checkbox for
 * "Automatic" or "Off" ([rule]) and, for a distro or an app, one that leaves
 * it to the level above ([inherited]). At most one is ticked, moving the
 * slider unticks both, and each names the scale it stands for, ticked or not.
 */
class GuiScaleSlider(
    private val context: Context,
    private val title: Int,
    private var chosen: Float?,
    private val inherited: Inherited?,
    private val rule: Rule,
    private val onPick: (Float?) -> Unit,
) {
    /** [label] is given the [scale] as text; null as for [Rule]. */
    class Inherited(val label: (String) -> String, val scale: () -> Float?)

    /** A [choice] that isn't a number, and the [scale] it comes to: null
     *  while no such display is connected. */
    class Rule private constructor(val choice: Float, val label: Int, val scale: () -> Float?) {
        companion object {
            fun automatic(scale: () -> Float?) = Rule(GuiScale.AUTOMATIC, R.string.gui_scale_automatic_is, scale)

            /** [usual]: the scale without keyboard and mouse. */
            fun off(usual: () -> Float) = Rule(GuiScale.OFF, R.string.gui_scale_desk_off, usual)
        }
    }

    val label = TextView(context)
    private val bar = SeekBar(context).apply {
        max = ((Settings.MAX_OUTPUT_SCALE - Settings.MIN_OUTPUT_SCALE) / Settings.OUTPUT_SCALE_STEP).roundToInt()
        // Room for a finger.
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, pad / 2)
    }
    private val inheritedBox = inherited?.let { CheckBox(context) }
    private val ruleBox = CheckBox(context)
    private var dragging = false
    private var moved = false

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipToPadding = false
        addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        inheritedBox?.let { addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
        addView(ruleBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    init {
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                moved = true
                chosen = at(progress)
                show()
                // Keys and accessibility services move it without a drag.
                if (!dragging) onPick(chosen)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                dragging = true
                moved = false
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                dragging = false
                if (moved) onPick(chosen)
            }
        })
        // Not checked-change listeners: those also hear show().
        inheritedBox?.setOnClickListener { pick(if (inheritedBox.isChecked) null else at(bar.progress)) }
        ruleBox.setOnClickListener { pick(if (ruleBox.isChecked) rule.choice else at(bar.progress)) }
        followDisplays()
        show()
    }

    private fun at(progress: Int): Float = Settings.MIN_OUTPUT_SCALE + progress * Settings.OUTPUT_SCALE_STEP

    private fun pick(choice: Float?) {
        chosen = choice
        show()
        onPick(choice)
    }

    private fun name(scale: Float?): String =
        scale?.let(Settings::formatOutputScale) ?: context.getString(R.string.gui_scale_automatic)

    /** Again after a change elsewhere that [inherited] or [rule] depend on. */
    fun show() {
        val ruled = rule.scale()
        val above = inherited?.scale?.invoke()
        val scale = when (chosen) {
            null -> above
            rule.choice -> ruled
            else -> chosen
        }
        label.setIfNew(context.getString(title, name(scale)))
        inheritedBox?.setIfNew(inherited!!.label(name(above)))
        ruleBox.setIfNew(
            if (ruled == null) context.getString(R.string.gui_scale_automatic_no_display)
            else context.getString(rule.label, name(ruled)),
        )
        inheritedBox?.isChecked = chosen == null
        ruleBox.isChecked = chosen == rule.choice
        // While it is dragged the finger decides.
        if (!dragging) bar.progress = (((scale ?: 1f) - Settings.MIN_OUTPUT_SCALE) / Settings.OUTPUT_SCALE_STEP).roundToInt()
    }

    private fun TextView.setIfNew(new: String) {
        if (text.toString() != new) text = new
    }

    /** A monitor plugged in or out changes what Automatic is. */
    private fun followDisplays() {
        val displays = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = show()
            override fun onDisplayRemoved(displayId: Int) = show()
            override fun onDisplayChanged(displayId: Int) = show()
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
                show()
            }

            override fun onViewDetachedFromWindow(v: View) = displays.unregisterDisplayListener(listener)
        })
    }
}
