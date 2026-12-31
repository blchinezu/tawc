package me.phie.tawc.pages

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.phie.tawc.R
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.look
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.symbol
import me.phie.tawc.ui.weight

/** The four places: a bar below them, or [rail] at the left edge of a wide window. */
@SuppressLint("ViewConstructor")
class HomeBar(context: Context, private val rail: Boolean, onPick: (Place) -> Unit) : LinearLayout(context) {
    private val items = Place.entries.associateWith { p -> Item(context, p).apply { setOnClickListener { onPick(p) } } }

    /** How many windows and installs there are. */
    var running = 0
        set(value) {
            if (field == value) return
            field = value
            items.getValue(Place.RUNNING).count(value)
        }

    init {
        setBackgroundColor(look.bg)
        if (rail) {
            orientation = VERTICAL
            setPadding(dp(8), dp(14), dp(8), dp(14))
            addView(
                ImageView(context).apply { setImageResource(R.drawable.ic_launcher_foreground) },
                LayoutParams(dp(72), dp(72)).also {
                    it.gravity = Gravity.CENTER_HORIZONTAL
                    it.bottomMargin = dp(6)
                },
            )
            for (i in items.values) addView(i, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = dp(8) })
        } else {
            setPadding(dp(8), dp(7), dp(8), dp(5))
            for (i in items.values) addView(i, LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }

    fun select(place: Place) = items.forEach { (p, item) -> item.on = p == place }

    private class Item(context: Context, place: Place) : LinearLayout(context) {
        private val res = when (place) {
            Place.APPS -> R.drawable.sym_grid_view
            Place.RUNNING -> R.drawable.sym_layers
            Place.DISTROS -> R.drawable.sym_deployed_code
            Place.SETTINGS -> R.drawable.sym_settings
        }
        private val name = context.getString(
            when (place) {
                Place.APPS -> R.string.place_apps
                Place.RUNNING -> R.string.place_running
                Place.DISTROS -> R.string.place_distros
                Place.SETTINGS -> R.string.place_settings
            },
        )
        private val pill = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE }
        private val word = TextView(context)
        private val badge = TextView(context)
        var on = false
            set(value) {
                field = value
                show()
            }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumHeight = dp(56)
            setPadding(0, dp(3), 0, dp(3))
            isFocusable = true
            foreground = context.focusRing(18f)
            contentDescription = name
            val top = FrameLayout(context)
            pill.setPadding(0, dp(4), 0, dp(4))
            top.addView(pill, FrameLayout.LayoutParams(dp(62), dp(32), Gravity.CENTER))
            badge.apply {
                look(11f, look.onAccent, 700)
                gravity = Gravity.CENTER
                background = context.shape(look.accent, 9f)
                minWidth = dp(18)
                setPadding(dp(5), 0, dp(5), 0)
                includeFontPadding = false
                visibility = View.GONE
            }
            top.addView(badge, FrameLayout.LayoutParams(WRAP_CONTENT, dp(18), Gravity.TOP or Gravity.CENTER_HORIZONTAL).also { it.marginStart = dp(28) })
            addView(top, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            word.text = name
            word.gravity = Gravity.CENTER
            word.maxLines = 1
            word.look(12.5f, look.muted, 500)
            addView(word, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(3) })
            show()
        }

        fun count(n: Int) {
            badge.visibility = if (n == 0) View.GONE else View.VISIBLE
            badge.text = if (n > 99) "99+" else n.toString()
            contentDescription = if (n == 0) name else "$name, $n"
        }

        private fun show() {
            isSelected = on
            pill.background = context.pressable(if (on) look.accentSoft else 0, 16f)
            pill.setImageDrawable(context.symbol(res, if (on) look.accentText else look.muted))
            word.setTextColor(if (on) look.ink else look.muted)
            word.typeface = weight(if (on) 600 else 500)
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Button"
        }
    }
}
