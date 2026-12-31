package me.phie.tawc.ui

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import me.phie.tawc.TawcActivity
import me.phie.tawc.pages.fitWindow

/** A screen of its own with the look of a page: a top bar, and a column below it. */
class Scaffold(val root: LinearLayout, val toolbar: TopBar, val content: LinearLayout)

/**
 * For what isn't a page of the home because it asks for a result or is
 * started by something else. The arrow leaves it. [widest]: how wide the
 * column gets, in dp; 0: as wide as the window.
 */
fun TawcActivity.buildChildScreen(title: CharSequence, widest: Int = 680): Scaffold {
    val most = if (widest == 0) Int.MAX_VALUE else dp(widest)
    fun column() = object : LinearLayout(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val given = MeasureSpec.getSize(widthMeasureSpec)
            super.onMeasure(MeasureSpec.makeMeasureSpec(minOf(given, most), MeasureSpec.EXACTLY), heightMeasureSpec)
        }
    }.apply { orientation = LinearLayout.VERTICAL }

    val outer = column()
    val bar = TopBar(this, title) { finish() }
    outer.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.setMargins(dp(16), dp(6), dp(16), 0) })
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(16))
    }
    outer.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(outer, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }
    fitWindow(root)
    return Scaffold(root, bar, content)
}

/** What a screen is mostly about: Install, Open. */
fun Context.primaryButton(label: CharSequence, onClick: () -> Unit): MaterialButton = button(label, ButtonKind.MAIN, onClick = onClick)

/** For what deletes. */
fun Context.destructiveButton(label: CharSequence, onClick: () -> Unit): MaterialButton = button(label, ButtonKind.DANGER, onClick = onClick)

/** For everything else. */
fun Context.tonalButton(label: CharSequence, onClick: () -> Unit): MaterialButton = button(label, ButtonKind.PLAIN, onClick = onClick)

/** A surface for what isn't a row. */
fun Context.tawcCard(): MaterialCardView =
    MaterialCardView(this).apply {
        strokeWidth = if (look.black) dp(1) else 0
        strokeColor = look.edge
        cardElevation = 0f
        radius = dpf(22f)
        setCardBackgroundColor(look.card)
    }

/** Convenience: vertical [LinearLayout.LayoutParams] with a bottom margin. */
fun verticalLp(width: Int, height: Int, bottomMargin: Int = 0): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(width, height).also { it.bottomMargin = bottomMargin }
