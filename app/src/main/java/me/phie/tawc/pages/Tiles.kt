package me.phie.tawc.pages

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import me.phie.tawc.R
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.TileGroup
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.pressable

/** An app's tile: its icon over its name. */
@SuppressLint("ViewConstructor")
internal class TileView(context: Context) : LinearLayout(context) {
    private val icon = AppIcon(context, AppIcons.TILE)
    private val name = TextView(context).apply {
        look(13f, look.ink, 450)
        gravity = Gravity.CENTER_HORIZONTAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(4), dp(9), dp(4), dp(8))
        clipChildren = false
        addView(icon, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(name, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(7) })
        background = context.pressable(0, 18f)
        foreground = context.focusRing(18f)
        isClickable = true
        isFocusable = true
    }

    fun show(e: LauncherEntry, open: Boolean) {
        val text = e.name.ifEmpty { e.id }
        name.text = text
        icon.show(e)
        icon.open = open
        alpha = if (e.hidden) 0.5f else 1f
        contentDescription = if (open) context.getString(R.string.run_step_name_open, text) else text
    }
}

/**
 * The Apps page's tiles in a grid as wide as there is room for, under and
 * between views that take a whole line.
 */
@SuppressLint("ViewConstructor")
internal class TileGrid(
    context: Context,
    private val tap: (LauncherEntry) -> Unit,
    private val menu: (View, LauncherEntry) -> Unit,
    private val groupMenu: (View, TileGroup) -> Unit,
) : RecyclerView(context) {
    sealed class Item {
        /** Shown as it is; [bleed]: up to the edges of the page. */
        class Fixed(val view: View, val bleed: Boolean = false, val top: Int = 0) : Item()
        /** The name of the group of the tiles below it. */
        class Label(val group: TileGroup, val text: String) : Item()
        class Tile(val entry: LauncherEntry, val open: Boolean) : Item()
    }

    private val items = Items()
    private val lines = GridLayoutManager(context, 4)

    init {
        lines.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (items.list.getOrNull(position) is Item.Tile) 1 else lines.spanCount
        }.also { it.isSpanIndexCacheEnabled = true }
        layoutManager = lines
        adapter = items
        itemAnimator = null
        clipToPadding = false
        clipChildren = false
        isVerticalScrollBarEnabled = false
        setPadding(dp(8), dp(6), dp(8), dp(24))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Columns follow the width: rotation, split screen, the pane beside.
        val room = w - paddingLeft - paddingRight
        val cell = if (room > dp(560)) 112 else 84
        val columns = (room / dp(cell)).coerceAtLeast(3)
        if (columns != lines.spanCount) post {
            lines.spanCount = columns
            items.notifyDataSetChanged()
        }
    }

    fun show(list: List<Item>) = items.show(list)

    private class Holder(val view: View) : ViewHolder(view)

    private inner class Items : Adapter<Holder>() {
        var list: List<Item> = emptyList()

        fun show(new: List<Item>) {
            val old = list
            list = new
            if (old.size != new.size || old.indices.any { !same(old[it], new[it]) }) notifyDataSetChanged()
        }

        private fun same(a: Item, b: Item): Boolean = when (a) {
            is Item.Fixed -> b is Item.Fixed && a.view === b.view
            is Item.Label -> b is Item.Label && a.group == b.group && a.text == b.text
            is Item.Tile -> b is Item.Tile && a.open == b.open && a.entry == b.entry
        }

        override fun getItemCount() = list.size

        // Each fixed view is its own kind: it is never used for something else.
        override fun getItemViewType(position: Int): Int = when (val i = list[position]) {
            is Item.Tile -> TILE
            is Item.Label -> LABEL
            is Item.Fixed -> i.view.id.takeIf { it > LABEL } ?: View.generateViewId().also { id -> i.view.id = id }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = when (viewType) {
            TILE -> Holder(TileView(context).apply { layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT) })
            LABEL -> Holder(LinearLayout(context).apply {
                layoutParams = line(0, false)
                // The space above belongs to the tiles before it.
                background = InsetDrawable(context.pressable(0, 12f), 0, dp(12), 0, 0)
                foreground = InsetDrawable(context.focusRing(12f), 0, dp(12), 0, 0)
                isFocusable = true
                ViewCompat.setAccessibilityHeading(this, true)
            })
            else -> {
                val item = list.first { it is Item.Fixed && it.view.id == viewType } as Item.Fixed
                (item.view.parent as? ViewGroup)?.removeView(item.view)
                item.view.layoutParams = line(item.top, item.bleed)
                Holder(item.view).apply { setIsRecyclable(false) }
            }
        }

        private fun line(top: Int, bleed: Boolean) = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            val side = if (bleed) -dp(8) else dp(8)
            setMargins(side, dp(top), side, 0)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            when (val i = list[position]) {
                is Item.Fixed -> Unit
                is Item.Label -> (holder.view as LinearLayout).apply {
                    removeAllViews()
                    addView(context.label(i.text), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    setOnLongClickListener {
                        groupMenu(it, i.group)
                        true
                    }
                    setOnContextClickListener {
                        groupMenu(it, i.group)
                        true
                    }
                }
                is Item.Tile -> (holder.view as TileView).apply {
                    show(i.entry, i.open)
                    setOnClickListener { tap(i.entry) }
                    setOnLongClickListener {
                        menu(it, i.entry)
                        true
                    }
                    // A mouse's right button, a pen's button.
                    setOnContextClickListener {
                        menu(it, i.entry)
                        true
                    }
                }
            }
        }
    }

    private companion object {
        const val TILE = 1
        const val LABEL = 2
    }
}
