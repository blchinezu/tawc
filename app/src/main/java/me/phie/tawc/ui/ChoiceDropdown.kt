package me.phie.tawc.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.core.text.inSpans

/** A dropdown whose items have a name and, in the open list, a line of detail. */
class ChoiceDropdown<T>(
    context: Context,
    private val items: List<Item<T>>,
    selected: T,
    onPick: (T) -> Unit,
) {
    class Item<T>(val value: T, val name: String, val detail: String = "")

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            row(convertView, parent, items[position].name)

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[position]
            if (item.detail.isEmpty()) return row(convertView, parent, item.name)
            val text = SpannableStringBuilder(item.name).append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(item.detail) }
            return row(convertView, parent, text)
        }
    }

    val view: Spinner = Spinner(context).apply {
        adapter = this@ChoiceDropdown.adapter
        val at = items.indexOfFirst { it.value == selected }.coerceAtLeast(0)
        setSelection(at)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            // Android reports the first selection as if it were a pick.
            private var last = at

            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == last) return
                last = position
                onPick(items[position].value)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun row(convertView: View?, parent: ViewGroup, text: CharSequence): View {
        val pad = (8 * parent.resources.displayMetrics.density).toInt()
        val tv = convertView as? TextView ?: TextView(parent.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(pad * 2, pad, pad * 2, pad)
        }
        tv.text = text
        return tv
    }
}
