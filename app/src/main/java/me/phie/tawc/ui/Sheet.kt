package me.phie.tawc.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import me.phie.tawc.R

/**
 * A few choices over the page they are for: from below on a narrow window, in
 * the middle of a wide one. Changes count at once, so it has no OK.
 */
class Sheet(private val context: Context, title: CharSequence, sub: CharSequence? = null) {
    val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(if (context.isWide) 22 else 12), dp(18), dp(26))
    }
    private val scroll = NestedScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(column)
    }
    private val dialog: Dialog = if (context.isWide) Centered(context, scroll) else BottomSheetDialog(context).apply {
        setContentView(scroll)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    /** After it closed, whichever way. */
    var onClosed: () -> Unit = {}

    init {
        if (!context.isWide) {
            column.addView(View(context).apply { background = context.shape(Mix.alpha(look.muted, 0.5f), 2f) }, LinearLayout.LayoutParams(context.dp(36), context.dp(4)).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = context.dp(14)
            })
        }
        column.addView(TextView(context).apply {
            text = title
            look(22f, look.ink, 700)
            letterSpacing = -0.01f
            setPadding(dp(4), 0, dp(4), dp(2))
            ViewCompat.setAccessibilityHeading(this, true)
        })
        if (sub != null) column.addView(context.subtitle(sub))
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val below = insets.getInsets(WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(0, 0, 0, if (context.isWide) 0 else below)
            insets
        }
        dialog.setOnDismissListener { onClosed() }
        dialog.setCanceledOnTouchOutside(true)
    }

    fun add(v: View, top: Int = 0): Sheet {
        column.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(top) })
        return this
    }

    val isShowing: Boolean get() = dialog.isShowing

    fun show(): Sheet {
        dialog.show()
        return this
    }

    fun close() = dialog.dismiss()

    private class Centered(context: Context, private val content: View) : AppCompatDialog(context, R.style.ThemeOverlay_Tawc_CenterSheet) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val frame = object : LinearLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val most = (resources.displayMetrics.heightPixels * 0.88f).toInt()
                    val given = MeasureSpec.getSize(heightMeasureSpec)
                    val h = if (given in 1 until most) given else most
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
                }
            }.apply {
                background = context.shape(look.bg, 30f, 30f, look.edge)
                clipToOutline = true
                addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            setContentView(frame, ViewGroup.LayoutParams(context.dp(500), WRAP_CONTENT))
            window?.apply {
                setLayout(context.dp(500), WRAP_CONTENT)
                setGravity(Gravity.CENTER)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
    }
}
