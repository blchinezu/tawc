package me.phie.tawc.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import kotlin.math.roundToInt

/** The colors of TAWC's own screens in the look in effect: light, dark or black (notes/appearance.md). */
class Look private constructor(val dark: Boolean, val black: Boolean, private val colors: IntArray) {
    val bg get() = colors[0]
    val card get() = colors[1]
    val card2 get() = colors[2]
    val ink get() = colors[3]
    val muted get() = colors[4]
    val line get() = colors[5]
    val edge get() = colors[6]
    val accent get() = colors[7]
    val onAccent get() = colors[8]
    val accentText get() = colors[9]
    val accentSoft get() = colors[10]
    val ok get() = colors[11]
    val warn get() = colors[12]
    val bad get() = colors[13]
    val onBad get() = colors[14]

    /** What a press or the pointer puts over a surface. */
    val ripple: ColorStateList get() = ColorStateList.valueOf(Mix.alpha(ink, 0.12f))

    companion object {
        private val ATTRS = intArrayOf(
            R.attr.tawcBg, R.attr.tawcCard, R.attr.tawcCard2, R.attr.tawcInk, R.attr.tawcMuted, R.attr.tawcLine,
            R.attr.tawcEdge, R.attr.tawcAccent, R.attr.tawcOnAccent, R.attr.tawcAccentText, R.attr.tawcAccentSoft,
            R.attr.tawcOk, R.attr.tawcWarn, R.attr.tawcBad, R.attr.tawcOnBad,
        )

        /** Of [context]'s theme, which must be a Theme.Tawc. */
        internal fun read(context: Context): Look {
            // obtainStyledAttributes wants them sorted, and gives them back in that order.
            val sorted = ATTRS.sortedArray()
            val a = context.obtainStyledAttributes(sorted)
            val colors = IntArray(ATTRS.size) { a.getColor(sorted.indexOf(ATTRS[it]), 0) }
            a.recycle()
            val dark = Mix.contrast(colors[0], WHITE) > Mix.contrast(colors[0], BLACK)
            return Look(dark, colors[0] == BLACK, colors)
        }

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val BLACK = 0xFF000000.toInt()
    }
}

/** The look of the screen this is on. */
val Context.look: Look
    get() {
        var c: Context = this
        while (c is ContextWrapper) {
            if (c is TawcActivity) return c.look
            c = c.baseContext
        }
        return Look.read(this)
    }

val View.look: Look get() = context.look

/** A context with TAWC's theme in the look in effect, where there is no [TawcActivity]: services, the compositor's windows. */
fun Context.tawcThemed(): Context {
    val config = android.content.res.Configuration(resources.configuration)
    val night = if (ThemeMode.isDark(this)) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
    config.uiMode = (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or night
    val themed = ContextThemeWrapper(this, R.style.Theme_Tawc)
    themed.applyOverrideConfiguration(config)
    if (ThemeMode.isBlack(this)) themed.theme.applyStyle(R.style.ThemeOverlay_Tawc_Black, true)
    return themed
}

// ---- sizes and text ---------------------------------------------------------

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density
fun View.dp(v: Int): Int = context.dp(v)
fun View.dpf(v: Float): Float = context.dpf(v)

private val weights = arrayOfNulls<Typeface>(10)

/** The device's font with [weight] (400 to 700). */
fun weight(weight: Int): Typeface = weights[weight / 100]
    ?: Typeface.create(Typeface.DEFAULT, weight, false).also { weights[weight / 100] = it }

fun TextView.look(sp: Float, color: Int, weight: Int = 400) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    typeface = weight(weight)
}

/** Text on the page: explanations, states. */
fun Context.note(text: CharSequence, color: Int = look.muted, sp: Float = 14.5f): TextView = TextView(this).apply {
    this.text = text
    look(sp, color)
    setLineSpacing(0f, 1.12f)
}

// ---- shapes -----------------------------------------------------------------

/** A filled shape with corners of [top] and [bottom] dp, pressed or not. */
fun Context.shape(color: Int, top: Float, bottom: Float = top, edge: Int = 0): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    val t = dpf(top)
    val b = dpf(bottom)
    cornerRadii = floatArrayOf(t, t, t, t, b, b, b, b)
    if (edge ushr 24 != 0) setStroke(dp(1).coerceAtLeast(1), edge)
}

/** [shape] that shows presses. */
fun Context.pressable(color: Int, top: Float, bottom: Float = top, edge: Int = 0): Drawable =
    RippleDrawable(look.ripple, shape(color, top, bottom, edge), shape(BLACK_MASK, top, bottom))

private const val BLACK_MASK = 0xFF000000.toInt()

/** One of TAWC's flat symbols (sym_*) in [color]. */
fun Context.symbol(res: Int, color: Int = look.muted): Drawable? =
    AppCompatResources.getDrawable(this, res)?.mutate()?.apply { setTint(color) }
