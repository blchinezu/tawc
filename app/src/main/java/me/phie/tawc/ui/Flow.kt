package me.phie.tawc.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** Views beside each other that go on in the next line when there is no more room; [gap] and [line] in dp. */
class FlowRow(context: Context, private val gap: Int = 16, private val line: Int = 5) : ViewGroup(context) {
    fun set(views: List<View>): FlowRow {
        removeAllViews()
        for (v in views) addView(v)
        return this
    }

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val most = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else width - paddingLeft - paddingRight
        val child = MeasureSpec.makeMeasureSpec(most.coerceAtMost(1 shl 20), MeasureSpec.AT_MOST)
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) getChildAt(i).measure(child, any)
        val (w, h) = place(most) { _, _, _ -> }
        setMeasuredDimension(resolveSize(w + paddingLeft + paddingRight, widthMeasureSpec), resolveSize(h + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        place(r - l - paddingLeft - paddingRight) { v, x, y ->
            val left = if (rtl) r - l - paddingRight - x - v.measuredWidth else paddingLeft + x
            v.layout(left, paddingTop + y, left + v.measuredWidth, paddingTop + y + v.measuredHeight)
        }
    }

    private fun place(most: Int, at: (View, Int, Int) -> Unit): Pair<Int, Int> {
        var x = 0
        var y = 0
        var widest = 0
        var high = 0
        var from = 0
        fun finish(to: Int) {
            var left = 0
            for (i in from until to) {
                val v = getChildAt(i)
                at(v, left, y + (high - v.measuredHeight) / 2)
                left += v.measuredWidth + dp(gap)
            }
        }
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (x > 0 && x + v.measuredWidth > most) {
                finish(i)
                from = i
                y += high + dp(line)
                x = 0
                high = 0
            }
            x += v.measuredWidth + dp(gap)
            widest = maxOf(widest, x - dp(gap))
            high = maxOf(high, v.measuredHeight)
        }
        finish(childCount)
        return widest to y + high
    }
}
