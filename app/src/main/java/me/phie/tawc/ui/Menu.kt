package me.phie.tawc.ui

import android.content.Context
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.ScrollView
import androidx.core.view.MenuCompat
import me.phie.tawc.R

/** A line of [menu]; a thin line divides those of different [group]s. */
class MenuRow(val icon: Int, val label: Int, val group: Int = 0, val danger: Boolean = false, val run: () -> Unit)

/** What a long press or a right click on [anchor] offers. */
fun Context.menu(anchor: View, rows: List<MenuRow>, gravity: Int = Gravity.CENTER) {
    val popup = PopupMenu(this, anchor, gravity)
    popup.setForceShowIcon(true)
    rows.forEachIndexed { i, row ->
        val color = if (row.danger) look.bad else look.ink
        val text = SpannableString(getString(row.label)).apply { setSpan(ForegroundColorSpan(color), 0, length, 0) }
        popup.menu.add(row.group, i, i, text).setIcon(
            // The menu puts it right at its edge.
            InsetDrawable(symbol(row.icon, if (row.danger) color else look.muted), dp(12), 0, 0, 0),
        )
    }
    MenuCompat.setGroupDividerEnabled(popup.menu, true)
    popup.setOnMenuItemClickListener {
        rows[it.itemId].run()
        true
    }
    popup.show()
}

/** Unfolds [rows] below [anchor], to pick one of them. */
fun Context.dropDown(anchor: View, rows: List<View>): PopupWindow {
    val list = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), 0, dp(8), 0)
        minimumWidth = maxOf(anchor.width, dp(200))
        rows.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { if (i > 0) it.topMargin = dp(4) }) }
    }
    val window = PopupWindow(ScrollView(this).apply { addView(list) }, WRAP_CONTENT, WRAP_CONTENT, true)
    window.setBackgroundDrawable(getDrawable(R.drawable.menu_bg))
    window.elevation = dpf(8f)
    // The background is set in at its sides.
    window.showAsDropDown(anchor, -dp(8), dp(6))
    return window
}
