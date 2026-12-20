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
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.R
import me.phie.tawc.install.EnabledGraphicsBackends
import me.phie.tawc.launcher.ChromiumVulkan
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.ZinkGpu

/** A backend's name as the Graphics lists show it: Zink is "(unstable)". */
fun Context.graphicsBackendLabel(backend: GraphicsBackend): String =
    if (backend == GraphicsBackend.LIBHYBRIS_ZINK) {
        getString(R.string.graphics_unstable, backend.displayName)
    } else {
        backend.displayName
    }

/** A backend's one-line description in the Graphics lists. */
fun graphicsBackendDetail(backend: GraphicsBackend): Int = when (backend) {
    GraphicsBackend.LIBHYBRIS -> R.string.graphics_backend_libhybris_detail
    GraphicsBackend.LIBHYBRIS_ZINK -> R.string.graphics_backend_libhybris_zink_detail
    GraphicsBackend.GFXSTREAM -> R.string.graphics_backend_gfxstream_detail
    GraphicsBackend.CPU -> R.string.graphics_backend_cpu_detail
}

/**
 * A program's "Graphics" dropdown, shared by Edit program and the launch
 * splash's Relaunch (notes/gpu-programs.md): Default, then the backends
 * this APK ships with Vulkan (where the GPU has Vulkan 1.1) right after
 * libhybris, which most programs use; libhybris+zink only where it can
 * run ([ZinkGpu.supported]). Every program gets every item,
 * since the launcher's Chromium check can miss; a stored choice that
 * can't run here is still listed, so it can be seen and changed.
 * [initial] null is Default; [onChange] runs on every pick.
 */
class GraphicsDropdown(
    private val context: Context,
    initial: GraphicsChoice?,
    default: Default,
    private val onChange: () -> Unit = {},
) {
    /** What Default means for this program: a name and a detail line. */
    data class Default(val label: String, val detail: String)

    private var default = default
    private val items: List<GraphicsChoice?> = buildList {
        add(null)
        val vulkan = ChromiumVulkan.supported(context)
        val backends = EnabledGraphicsBackends.enabled
            .filter { it != GraphicsBackend.LIBHYBRIS_ZINK || ZinkGpu.supported(context) }
        if (vulkan && GraphicsBackend.LIBHYBRIS !in backends) add(GraphicsChoice.Vulkan)
        for (backend in backends) {
            add(GraphicsChoice.Backend(backend))
            if (vulkan && backend == GraphicsBackend.LIBHYBRIS) add(GraphicsChoice.Vulkan)
        }
        if (initial != null && initial !in this) add(initial)
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            row(convertView, parent, name(items[position]))

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val choice = items[position]
            val text = SpannableStringBuilder()
                .append(name(choice))
                .append('\n')
                .inSpans(RelativeSizeSpan(0.85f)) { append(detail(choice)) }
            return row(convertView, parent, text)
        }
    }

    val view: Spinner = Spinner(context).apply {
        adapter = this@GraphicsDropdown.adapter
        setSelection(items.indexOf(initial).coerceAtLeast(0))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = onChange()
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /** The pick; null is Default. */
    val value: GraphicsChoice? get() = items[view.selectedItemPosition]

    /** Default's meaning changed (Edit program's Terminal box). */
    fun setDefault(d: Default) {
        if (d == default) return
        default = d
        adapter.notifyDataSetChanged()
    }

    private fun name(choice: GraphicsChoice?): String = when (choice) {
        null -> context.getString(R.string.graphics_default, default.label)
        GraphicsChoice.Vulkan -> context.getString(R.string.graphics_vulkan)
        is GraphicsChoice.Backend -> context.graphicsBackendLabel(choice.backend)
    }

    private fun detail(choice: GraphicsChoice?): String = when (choice) {
        null -> default.detail
        GraphicsChoice.Vulkan -> context.getString(R.string.graphics_vulkan_detail)
        is GraphicsChoice.Backend -> context.getString(graphicsBackendDetail(choice.backend))
    }

    private fun row(convertView: View?, parent: ViewGroup, text: CharSequence): View {
        val pad = (8 * context.resources.displayMetrics.density).toInt()
        val tv = convertView as? TextView ?: TextView(parent.context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(pad * 2, pad, pad * 2, pad)
        }
        tv.text = text
        return tv
    }

    companion object {
        /**
         * Default for a program: Vulkan for a Chromium-family program
         * ([chromium]) where Vulkan runs and [ChromiumVulkan.ON_BY_DEFAULT],
         * else the Settings driver [settings].
         */
        fun defaultFor(context: Context, chromium: Boolean, settings: GraphicsBackend): Default =
            if (chromium && ChromiumVulkan.ON_BY_DEFAULT && ChromiumVulkan.supported(context)) {
                Default(
                    context.getString(R.string.graphics_vulkan),
                    context.getString(R.string.graphics_default_chromium_detail),
                )
            } else {
                Default(context.graphicsBackendLabel(settings), context.getString(R.string.graphics_default_settings_detail))
            }
    }
}
