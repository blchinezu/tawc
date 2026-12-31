package me.phie.tawc.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.children
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.radiobutton.MaterialRadioButton
import me.phie.tawc.R
import kotlin.math.roundToInt

/** A part of a [RowGroup]; the first and the last one have the round corners. */
interface Shaped {
    fun corners(first: Boolean, last: Boolean)
}

private const val OUTER = 22f
private const val INNER = 6f

/** Rows that belong together, one below the other with a thin gap. */
class RowGroup(context: Context) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    fun add(vararg rows: View?): RowGroup {
        for (r in rows) if (r != null) addView(r, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return this
    }

    /** Shows [rows] instead of what is in it. */
    fun set(rows: List<View>) {
        if (rows.size == childCount && rows.indices.all { getChildAt(it) === rows[it] }) return
        removeAllViews()
        for (r in rows) {
            (r.parent as? ViewGroup)?.removeView(r)
            addView(r, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val shown = children.filter { it.visibility != GONE }.toList()
        shown.forEachIndexed { i, v ->
            (v as? Shaped)?.corners(i == 0, i == shown.lastIndex)
            val gap = if (i == 0) 0 else dp(3)
            (v.layoutParams as LayoutParams).let { if (it.topMargin != gap) it.topMargin = gap }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

fun Context.group(vararg rows: View?): RowGroup = RowGroup(this).add(*rows)

/** Any view as a part of a [RowGroup]. */
open class RowBox(context: Context) : LinearLayout(context), Shaped {
    private var top = OUTER
    private var bottom = OUTER
    private var shaped = false

    /** Set while it is what the pane beside it shows. */
    var chosen = false
        set(value) {
            if (field == value) return
            field = value
            shape()
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(62)
        setPadding(dp(16), dp(11), dp(16), dp(11))
    }

    override fun corners(first: Boolean, last: Boolean) {
        val t = if (first) OUTER else INNER
        val b = if (last) OUTER else INNER
        if (shaped && t == top && b == bottom) return
        top = t
        bottom = b
        shape()
    }

    protected fun shape() {
        shaped = true
        val look = context.look
        val color = if (chosen) look.accentSoft else look.card
        val edge = if (chosen) 0 else look.edge
        background = if (isClickable) context.pressable(color, top, bottom, edge) else context.shape(color, top, bottom, edge)
        foreground = if (isClickable) context.focusRing(top, bottom) else null
    }

    override fun setOnClickListener(l: OnClickListener?) {
        super.setOnClickListener(l)
        if (l == null) isClickable = false
        if (shaped) shape()
    }
}

/**
 * One line of a [RowGroup]: a symbol or picture, a title with a detail below
 * it, a value at the end and maybe a switch, a dot to pick or an arrow.
 */
@SuppressLint("ViewConstructor")
class Row(context: Context, private val kind: Kind = Kind.PLAIN) : RowBox(context) {
    enum class Kind { PLAIN, SWITCH, RADIO, CHECK }

    private var lead: View? = null
    private val mark: CompoundButton? = when (kind) {
        Kind.PLAIN -> null
        Kind.SWITCH -> MaterialSwitch(context)
        Kind.RADIO -> MaterialRadioButton(context)
        Kind.CHECK -> MaterialCheckBox(context)
    }?.apply {
        isClickable = false
        isFocusable = false
        background = null
        minimumHeight = 0
        minimumWidth = 0
        minHeight = 0
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val titleView = TextView(context).apply { look(16f, look.ink, 500) }
    private val detailView = TextView(context).apply {
        look(13.5f, look.muted)
        setLineSpacing(0f, 1.08f)
        visibility = GONE
    }
    private val valueView = TextView(context).apply {
        look(15f, look.muted)
        gravity = Gravity.END
        visibility = GONE
    }
    private val texts = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(titleView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(detailView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(1) })
    }

    init {
        // Its picture is 32 dp with the circle in the middle.
        if (kind == Kind.RADIO && mark != null) addView(mark, LayoutParams(dp(32), dp(32)).also { it.marginStart = -dp(6); it.marginEnd = dp(10) })
        addView(texts, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(valueView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginStart = dp(12) })
        if (kind != Kind.PLAIN && kind != Kind.RADIO && mark != null) {
            val size = if (kind == Kind.SWITCH) WRAP_CONTENT else dp(32)
            addView(mark, LayoutParams(size, size).also { it.marginStart = dp(14) })
        }
    }

    var title: CharSequence = ""
        set(value) {
            if (field.toString() == value.toString()) return
            field = value
            titleView.text = value
        }

    /** What is below the title; [own] marks it as set right here. */
    var detail: CharSequence? = null
        set(value) {
            if (field?.toString().orEmpty() == value?.toString().orEmpty()) return
            field = value
            showDetail()
        }

    var own = false
        set(value) {
            if (field == value) return
            field = value
            showDetail()
        }

    /** Another color than the usual one for [detail], or 0. */
    var detailColor = 0
        set(value) {
            if (field == value) return
            field = value
            showDetail()
        }

    var value: CharSequence? = null
        set(new) {
            if (field?.toString().orEmpty() == new?.toString().orEmpty()) return
            field = new
            valueView.text = new
            valueView.visibility = if (new.isNullOrEmpty()) GONE else VISIBLE
        }

    /** Of a switch, a dot or a box. Setting it here tells nobody. */
    var checked: Boolean
        get() = mark?.isChecked == true
        set(value) {
            if (mark != null && mark.isChecked != value) mark.isChecked = value
        }

    var danger = false
        set(value) {
            field = value
            titleView.setTextColor(if (value) look.bad else look.ink)
            (lead as? ImageView)?.drawable?.setTint(if (value) look.bad else look.muted)
        }

    /** More than one line of [title] is cut. */
    fun oneLine(): Row {
        titleView.maxLines = 1
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        return this
    }

    private fun showDetail() {
        val text = detail
        detailView.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        detailView.setTextColor(if (detailColor != 0) detailColor else if (own) look.accentText else look.muted)
        detailView.typeface = weight(if (own) 500 else 400)
        detailView.text = if (!own || text.isNullOrEmpty()) text else SpannableStringBuilder("\u200b").append(text).apply {
            setSpan(DotSpan(look.accent, dpf(7f), dpf(6f)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    fun symbol(res: Int, color: Int = look.muted): Row = leading(ImageView(context).apply { setImageDrawable(context.symbol(res, color)) }, 24)

    /** [view] at the start, [size] dp wide and high, or as it wants with 0. */
    fun leading(view: View, size: Int = 0): Row {
        lead?.let(::removeView)
        lead = view
        val s = if (size == 0) WRAP_CONTENT else dp(size)
        view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(view, if (kind == Kind.RADIO) 1 else 0, LayoutParams(s, s).also { it.marginEnd = dp(15) })
        return this
    }

    /** [view] at the end, after everything else. */
    fun trailing(view: View, size: Int = 0): Row {
        val s = if (size == 0) WRAP_CONTENT else dp(size)
        addView(view, LayoutParams(s, s).also { it.marginStart = dp(10) })
        return this
    }

    /** [view] below title and detail. */
    fun below(view: View, top: Int = 7): Row {
        texts.addView(view, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(top) })
        return this
    }

    /** An arrow: a tap opens another page. */
    fun arrow(): Row = trailing(
        ImageView(context).apply {
            setImageDrawable(context.symbol(R.drawable.sym_chevron_right))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        },
        22,
    )

    fun click(action: () -> Unit): Row {
        setOnClickListener { action() }
        return this
    }

    /** A tap turns a switch or box around and says so to [change]; a dot only ever turns on. */
    fun change(change: (Boolean) -> Unit): Row = click {
        val now = kind == Kind.RADIO || !checked
        checked = now
        change(now)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (MeasureSpec.getSize(widthMeasureSpec) * 0.45f).roundToInt()
        if (valueView.maxWidth != max) valueView.maxWidth = max
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        mark?.isEnabled = enabled
        val alpha = if (enabled) 1f else 0.45f
        texts.alpha = alpha
        lead?.alpha = alpha
        valueView.alpha = alpha
    }

    override fun getAccessibilityClassName(): CharSequence = when (kind) {
        Kind.PLAIN -> super.getAccessibilityClassName()
        Kind.SWITCH -> Switch::class.java.name
        Kind.RADIO -> RadioButton::class.java.name
        Kind.CHECK -> CheckBox::class.java.name
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (kind == Kind.PLAIN) {
            info.isSelected = chosen
        } else {
            info.isCheckable = true
            info.isChecked = checked
        }
    }
}

/** A plain row; [go]: it opens another page. */
fun Context.row(
    title: CharSequence,
    detail: CharSequence? = null,
    icon: Int = 0,
    value: CharSequence? = null,
    go: Boolean = false,
    danger: Boolean = false,
    onClick: (() -> Unit)? = null,
): Row = Row(this).also { r ->
    r.title = title
    r.detail = detail
    r.value = value
    if (icon != 0) r.symbol(icon)
    if (go) r.arrow()
    if (danger) r.danger = true
    if (onClick != null) r.click(onClick)
}

fun Context.switchRow(title: CharSequence, detail: CharSequence? = null, icon: Int = 0, on: Boolean = false, onChange: (Boolean) -> Unit): Row =
    checkable(Row.Kind.SWITCH, title, detail, icon, on, onChange)

fun Context.radioRow(title: CharSequence, detail: CharSequence? = null, on: Boolean = false, onPick: () -> Unit): Row =
    checkable(Row.Kind.RADIO, title, detail, 0, on) { onPick() }

fun Context.checkRow(title: CharSequence, detail: CharSequence? = null, on: Boolean = false, onChange: (Boolean) -> Unit): Row =
    checkable(Row.Kind.CHECK, title, detail, 0, on, onChange)

private fun Context.checkable(kind: Row.Kind, title: CharSequence, detail: CharSequence?, icon: Int, on: Boolean, onChange: (Boolean) -> Unit) =
    Row(this, kind).also { r ->
        r.title = title
        r.detail = detail
        if (icon != 0) r.symbol(icon)
        r.checked = on
        r.change(onChange)
    }

/** [rows] of [radioRow] of which one is on. */
fun List<Row>.pickOnly(row: Row) = forEach { it.checked = it === row }

/** A small filled circle in a line of text, with [gap] after it. */
private class DotSpan(private val color: Int, private val size: Float, private val gap: Float) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int = (size + gap).roundToInt()

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val old = paint.color
        paint.color = color
        val middle = y + (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2
        canvas.drawCircle(x + size / 2, middle, size / 2, paint)
        paint.color = old
    }
}

/** Shows where the keyboard is; touch never sees it. */
fun Context.focusRing(top: Float, bottom: Float = top): StateListDrawable = StateListDrawable().apply {
    val ring = shape(0, top, bottom).apply { setStroke(dp(2), look.accent) }
    addState(intArrayOf(android.R.attr.state_focused), ring)
    addState(intArrayOf(), GradientDrawable().apply { setColor(0) })
}
