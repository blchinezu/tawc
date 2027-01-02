package me.phie.tawc.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import me.phie.tawc.R

/** From this width on there is room for a list and its details side by side. */
const val WIDE_DP = 760

val Context.isWide: Boolean get() = resources.configuration.screenWidthDp >= WIDE_DP

// ---- texts ------------------------------------------------------------------

/** The name of a place. */
fun Context.heading(text: CharSequence): TextView = TextView(this).apply {
    this.text = text
    look(30f, look.ink, 700)
    letterSpacing = -0.02f
    setPadding(dp(4), dp(10), dp(4), dp(4))
    ViewCompat.setAccessibilityHeading(this, true)
}

/** The line below a [heading] or a page's title. */
fun Context.subtitle(text: CharSequence): TextView = note(text).apply { setPadding(dp(4), 0, dp(4), dp(10)) }

/** What the rows below it are about, with maybe a word to tap at the end. */
fun Context.label(text: CharSequence, action: CharSequence? = null, onAction: (() -> Unit)? = null): View {
    val name = TextView(this).apply {
        this.text = text
        look(14f, look.muted, 600)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    if (action == null || onAction == null) return name.apply { setPadding(dp(6), dp(20), dp(6), dp(8)) }
    return LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(12), 0, 0)
        addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(TextView(context).apply {
            this.text = action
            look(14f, look.accentText, 600)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(10), 0, dp(10), 0)
            background = pressable(0, 14f)
            foreground = focusRing(14f)
            setOnClickListener { onAction() }
        })
    }
}

// ---- buttons ----------------------------------------------------------------

enum class ButtonKind { MAIN, PLAIN, TEXT, DANGER }

/** A button with a word, and maybe a symbol before it. */
fun Context.button(label: CharSequence, kind: ButtonKind = ButtonKind.PLAIN, icon: Int = 0, small: Boolean = false, onClick: () -> Unit): MaterialButton =
    MaterialButton(this).apply {
        text = label
        isAllCaps = false
        typeface = weight(600)
        textSize = if (small) 14.5f else 15.5f
        insetTop = 0
        insetBottom = 0
        minHeight = dp(if (small) 40 else 48)
        minimumHeight = minHeight
        minWidth = 0
        minimumWidth = 0
        val side = dp(if (small) 16 else 22)
        setPadding(side, dp(6), side, dp(6))
        cornerRadius = dp(24)
        elevation = 0f
        stateListAnimator = null
        if (icon != 0) {
            setIconResource(icon)
            iconSize = dp(if (small) 18 else 22)
            iconPadding = dp(8)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        paint(kind)
        setOnClickListener { onClick() }
    }

/** Gives a button of [button] the colors of [kind]. */
fun MaterialButton.paint(kind: ButtonKind) {
    val l = context.look
    val (fill, text) = when (kind) {
        ButtonKind.MAIN -> l.accent to l.onAccent
        ButtonKind.PLAIN -> l.card2 to l.ink
        ButtonKind.TEXT -> 0 to l.accentText
        ButtonKind.DANGER -> l.bad to l.onBad
    }
    val off = intArrayOf(-android.R.attr.state_enabled)
    val on = intArrayOf()
    backgroundTintList = ColorStateList(arrayOf(off, on), intArrayOf(if (fill == 0) 0 else l.card2, fill))
    val colors = ColorStateList(arrayOf(off, on), intArrayOf(Mix.alpha(l.muted, 0.6f), text))
    setTextColor(colors)
    iconTint = colors
    rippleColor = l.ripple
    foreground = context.focusRing(24f)
}

/** A round button that is only a symbol; [description] is read out and shown on a long press or under a mouse. */
fun Context.iconButton(icon: Int, description: CharSequence, color: Int = look.ink, onClick: (View) -> Unit): ImageButton = ImageButton(this).apply {
    setImageDrawable(symbol(icon, color))
    contentDescription = description
    tooltipText = description
    background = pressable(0, 24f)
    foreground = focusRing(24f)
    scaleType = ImageView.ScaleType.CENTER
    minimumWidth = dp(48)
    minimumHeight = dp(48)
    setOnClickListener { onClick(it) }
}

/** A symbol above a word, a few of them beside each other ([quickRow]). */
@SuppressLint("ViewConstructor")
class QuickButton(context: Context, icon: Int, label: CharSequence, private val toggle: Boolean = false, onClick: () -> Unit) : LinearLayout(context) {
    private val picture = ImageView(context)
    private val word = TextView(context)
    private var icon = icon

    /** On: a state that is in effect, such as "Keep awake". */
    var on = false
        set(value) {
            field = value
            show()
        }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = dp(76)
        setPadding(dp(2), dp(8), dp(2), dp(8))
        addView(picture, LayoutParams(dp(24), dp(24)))
        word.look(13f, look.ink, 500)
        word.gravity = Gravity.CENTER
        word.maxLines = 2
        word.text = label
        addView(word, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(6) })
        setOnClickListener { onClick() }
        foreground = context.focusRing(20f)
        show()
    }

    fun set(icon: Int, label: CharSequence) {
        this.icon = icon
        word.text = label
        show()
    }

    private fun show() {
        val l = look
        val color = if (on) l.accentText else l.ink
        background = context.pressable(if (on) l.accentSoft else l.card, 20f, 20f, if (on) 0 else l.edge)
        picture.setImageDrawable(context.symbol(icon, color))
        word.setTextColor(color)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (toggle) {
            info.isCheckable = true
            info.isChecked = on
        }
    }
}

fun Context.quickRow(vararg buttons: View?): LinearLayout = LinearLayout(this).apply {
    isBaselineAligned = false
    setPadding(0, dp(14), 0, dp(4))
    buttons.filterNotNull().forEachIndexed { i, b ->
        addView(b, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).also { if (i > 0) it.marginStart = dp(8) })
    }
}

// ---- bars, chips, fields ----------------------------------------------------

/** The top of a page that was opened from another one: back, its name, what it is about, actions. */
@SuppressLint("ViewConstructor")
class TopBar(context: Context, title: CharSequence, sub: CharSequence? = null, onBack: (() -> Unit)?) : LinearLayout(context) {
    private val name = TextView(context).apply {
        look(21f, look.ink, 600)
        letterSpacing = -0.01f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val about = TextView(context).apply { look(13.5f, look.muted) }

    var title: CharSequence = ""
        set(value) {
            field = value
            name.text = value
        }

    var sub: CharSequence? = null
        set(value) {
            field = value
            about.text = value
            about.visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        setPadding(0, 0, 0, dp(8))
        if (onBack != null) {
            addView(
                context.iconButton(R.drawable.sym_arrow_back, context.getString(androidx.appcompat.R.string.abc_action_bar_up_description)) { onBack() },
                LayoutParams(dp(48), dp(48)).also { it.marginStart = -dp(6) },
            )
        }
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
            addView(name)
            addView(about)
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        this.title = title
        this.sub = sub
    }

    fun action(view: View): TopBar {
        addView(view, LayoutParams(if (view is ImageButton) dp(48) else WRAP_CONTENT, if (view is ImageButton) dp(48) else WRAP_CONTENT))
        return this
    }
}

/** A round field to type a search in; [onText] hears every change. */
@SuppressLint("ViewConstructor")
class SearchField(context: Context, hint: CharSequence, private val onText: (String) -> Unit) : LinearLayout(context) {
    val edit: EditText = EditText(context).apply {
        this.hint = hint
        look(16f, look.ink)
        setHintTextColor(look.muted)
        background = null
        setSingleLine()
        inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        setPadding(0, 0, 0, 0)
    }
    private val clear = context.iconButton(R.drawable.sym_close, context.getString(R.string.action_clear_search), look.muted) { edit.setText("") }

    var text: String
        get() = edit.text.toString()
        set(value) {
            if (value == text) return
            edit.setText(value)
            edit.setSelection(value.length)
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        background = context.shape(look.card, 26f, 26f, look.edge)
        setPadding(dp(18), 0, dp(2), 0)
        addView(ImageView(context).apply { setImageDrawable(context.symbol(R.drawable.sym_search)) }, LayoutParams(dp(22), dp(22)).also { it.marginEnd = dp(12) })
        addView(edit, LayoutParams(0, MATCH_PARENT, 1f))
        addView(clear, LayoutParams(dp(48), dp(48)))
        clear.visibility = View.GONE
        edit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                clear.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
                onText(s.toString())
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(52), MeasureSpec.EXACTLY))
}

/** One of a few to pick from in a line that scrolls sideways ([chipStrip]). */
@SuppressLint("ViewConstructor")
class Chip(context: Context, text: CharSequence, lead: View? = null, soft: Int = context.look.accentSoft, ink: Int = context.look.accentText) :
    LinearLayout(context) {
    private val word = TextView(context)
    private val soft = soft
    private val ink = ink

    var on = false
        set(value) {
            field = value
            show()
        }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(if (lead == null) 16 else 9), 0, dp(16), 0)
        if (lead != null) addView(lead, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = dp(9) })
        word.look(16f, look.muted, 500)
        word.maxLines = 1
        word.text = text
        addView(word)
        foreground = context.focusRing(24f)
        show()
    }

    fun trailing(view: View, width: Int, height: Int = width, gap: Int = 9) {
        addView(view, LayoutParams(dp(width), dp(height)).also { it.marginStart = dp(gap) })
    }

    /** As wide as its row, with what is [trailing] at the end of it. */
    fun spread() {
        word.layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
    }

    /** Cuts the word off at [width] dp. */
    fun maxText(width: Int) {
        word.maxWidth = dp(width)
        word.ellipsize = TextUtils.TruncateAt.END
    }

    private fun show() {
        background = context.pressable(if (on) soft else 0, 24f)
        word.setTextColor(if (on) ink else look.muted)
        word.typeface = weight(if (on) 600 else 500)
        isSelected = on
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/** Views in a line that scrolls sideways, up to the edges of the page ([bleed] dp on each side). */
class Strip(context: Context, private val gap: Int, bleed: Int) : HorizontalScrollView(context) {
    val line = LinearLayout(context).apply {
        setPadding(dp(bleed), 0, dp(bleed), 0)
        gravity = Gravity.CENTER_VERTICAL
    }

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        isFillViewport = true
        addView(line)
    }

    fun set(views: List<View>) {
        line.removeAllViews()
        views.forEachIndexed { i, v -> line.addView(v, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { if (i > 0) it.marginStart = dp(gap) }) }
    }

    /** Scrolls so far that [v] can be seen. */
    fun reveal(v: View) = post {
        if (v.left < scrollX || v.right > scrollX + width) smoothScrollTo((v.left - dp(24)).coerceAtLeast(0), 0)
    }
}

/** Two or three words of which one is on. */
@SuppressLint("ViewConstructor")
class Segments(context: Context, words: List<CharSequence>, on: Int, private val onPick: (Int) -> Unit) : LinearLayout(context) {
    private val parts = words.mapIndexed { i, w ->
        TextView(context).apply {
            text = w
            look(14.5f, look.muted, 500)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnClickListener {
                if (this@Segments.on != i) {
                    this@Segments.on = i
                    onPick(i)
                }
            }
        }
    }

    var on = on
        set(value) {
            field = value
            show()
        }

    init {
        background = context.shape(look.card2, 16f)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        for (p in parts) addView(p, LayoutParams(0, MATCH_PARENT, 1f))
        show()
    }

    private fun show() = parts.forEachIndexed { i, p ->
        val chosen = i == on
        val fill = if (!chosen) 0 else if (look.black) 0xFF34363B.toInt() else look.card
        p.background = context.pressable(fill, 13f)
        p.foreground = context.focusRing(13f)
        p.setTextColor(if (chosen) look.ink else look.muted)
        p.typeface = weight(if (chosen) 600 else 500)
        p.isSelected = chosen
    }
}

// ---- small things -----------------------------------------------------------

/** A small filled circle: running. */
fun Context.dot(color: Int = look.ok): View = View(this).apply {
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

fun Context.symbolView(res: Int, color: Int = look.muted): ImageView = ImageView(this).apply {
    setImageDrawable(symbol(res, color))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** How far something is; under 0 means nobody knows. */
fun Context.progressBar(): LinearProgressIndicator = LinearProgressIndicator(this).apply {
    trackThickness = dp(5)
    trackCornerRadius = dp(3)
    trackColor = look.card2
    setIndicatorColor(look.accent)
}

fun LinearProgressIndicator.show(percent: Int) {
    val unknown = percent < 0
    if (isIndeterminate != unknown) {
        // It can't switch while it is seen.
        visibility = View.INVISIBLE
        isIndeterminate = unknown
        visibility = View.VISIBLE
    }
    if (!unknown) setProgressCompat(percent.coerceIn(0, 100), false)
}

/** A card with [children] below each other. */
fun Context.card(vararg children: View, radius: Float = 26f, pad: Int = 16): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = shape(look.card, radius, radius, look.edge)
    setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
    for (c in children) addView(c, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

/** What a page shows while it has nothing: a picture, a sentence and maybe a button. */
fun Context.emptyState(picture: Drawable?, width: Int, height: Int, title: CharSequence, text: CharSequence?, button: View? = null): View =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(26), dp(40), dp(26), dp(40))
        if (picture != null) addView(ImageView(context).apply { setImageDrawable(picture) }, LinearLayout.LayoutParams(dp(width), dp(height)))
        addView(TextView(context).apply {
            this.text = title
            look(24f, look.ink, 700)
            gravity = Gravity.CENTER
            letterSpacing = -0.02f
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(16) })
        if (text != null) addView(note(text).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
        if (button != null) addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = dp(20) })
    }

/** A column with the page's margins that scrolls, no wider than [widest] dp. */
class PageColumn(context: Context, start: Int = 16, end: Int = 16, private val widest: Int = 0) : androidx.core.widget.NestedScrollView(context) {
    val column = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            super.onMeasure(widthFor(widthMeasureSpec), heightMeasureSpec)
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(start), dp(6), dp(end), dp(28))
    }

    init {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** How wide the column is in what [spec] gives. */
    fun widthFor(spec: Int): Int {
        val given = MeasureSpec.getSize(spec)
        val most = if (widest == 0) given else minOf(given, dp(widest) + column.paddingLeft + column.paddingRight)
        return MeasureSpec.makeMeasureSpec(most, MeasureSpec.EXACTLY)
    }

    fun add(v: View, top: Int = 0): PageColumn {
        column.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(top) })
        return this
    }
}
