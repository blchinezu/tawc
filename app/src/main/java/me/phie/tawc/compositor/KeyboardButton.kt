package me.phie.tawc.compositor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.roundToInt
import me.phie.tawc.R

/**
 * The floating keyboard button over a Linux window (notes/text-input.md
 * "Keyboard button"): a tap raises the on-screen keyboard where TAWC
 * can't see the text fields, and what is typed then goes to the window
 * as key presses ([KeyPresses]) unless a text field takes it. A drag moves
 * it anywhere in the window; the place is kept per program as fractions
 * of the window, so it survives rotation and resizing. Shown when
 * [wanted], and hidden while the keyboard is up or a physical keyboard is
 * connected, which types everywhere anyway.
 */
@SuppressLint("ClickableViewAccessibility")
internal class KeyboardButton(
    private val context: Context,
    private val parent: FrameLayout,
    private val onTap: () -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private val size = (48 * density).roundToInt()
    private val margin = (16 * density).roundToInt()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Fractions of the free room (window minus button) from the top left. */
    private var fx = 1f
    private var fy = 1f
    private var program = ""

    var wanted = false
        set(v) { field = v; refresh() }
    var imeVisible = false
        set(v) { field = v; refresh() }
    var physicalKeyboard = false
        set(v) { field = v; refresh() }
    var opacity = 0.75f
        set(v) { field = v; view.alpha = v }

    val view: ImageView = ImageView(context).apply {
        setImageResource(R.drawable.ic_keyboard)
        contentDescription = context.getString(R.string.keyboard_button_description)
        scaleType = ImageView.ScaleType.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF37474F.toInt())
        }
        elevation = 6 * density
        alpha = opacity
        visibility = View.GONE
        isClickable = true
        setOnClickListener { onTap() }
        setOnTouchListener(Drag())
    }

    init {
        parent.addView(view, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START))
        // After the pass: moving the button asks for another layout.
        parent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> view.post { place() } }
    }

    /** The window's program ("installId/desktopId", or empty): picks its kept place. */
    fun setProgram(key: String) {
        if (key == program) return
        program = key
        val saved = prefs.getString(key, null)?.split(';')?.mapNotNull { it.toFloatOrNull() }
        if (saved != null && saved.size == 2) {
            fx = saved[0].coerceIn(0f, 1f)
            fy = saved[1].coerceIn(0f, 1f)
        } else {
            fx = 1f
            fy = 1f
        }
        place()
    }

    private fun refresh() {
        view.visibility = if (wanted && !imeVisible && !physicalKeyboard) View.VISIBLE else View.GONE
    }

    /** Free room inside the parent's padding (system bars, the keyboard). */
    private fun roomX() = (parent.width - parent.paddingLeft - parent.paddingRight - size - 2 * margin).coerceAtLeast(0)
    private fun roomY() = (parent.height - parent.paddingTop - parent.paddingBottom - size - 2 * margin).coerceAtLeast(0)

    private fun place() {
        val lp = view.layoutParams as FrameLayout.LayoutParams
        val x = margin + (fx * roomX()).roundToInt()
        val y = margin + (fy * roomY()).roundToInt()
        if (lp.leftMargin != x || lp.topMargin != y) {
            lp.leftMargin = x
            lp.topMargin = y
            view.layoutParams = lp
        }
    }

    /** A touch that moves past the slop drags the button; one that doesn't is a tap. */
    private inner class Drag : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startFx = 0f
        private var startFy = 0f
        private var dragging = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startFx = fx
                    startFy = fy
                    dragging = false
                    v.alpha = 1f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        fx = (startFx + if (roomX() > 0) dx / roomX() else 0f).coerceIn(0f, 1f)
                        fy = (startFy + if (roomY() > 0) dy / roomY() else 0f).coerceIn(0f, 1f)
                        place()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = opacity
                    if (dragging) {
                        prefs.edit { putString(program, "$fx;$fy") }
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                    }
                }
            }
            return true
        }
    }

    companion object {
        private const val PREFS = "keyboard_button_places"
    }
}
