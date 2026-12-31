package me.phie.tawc.ui

import android.content.Context
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.R
import me.phie.tawc.install.EnabledGraphicsBackends
import me.phie.tawc.launcher.ChromiumVulkan
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.ZinkGpu

/** A graphics driver in words: Zink is "(unstable)". */
fun Context.graphicsName(choice: GraphicsChoice): String = when (choice) {
    GraphicsChoice.Vulkan -> getString(R.string.graphics_vulkan)
    is GraphicsChoice.Backend ->
        if (choice.backend == GraphicsBackend.LIBHYBRIS_ZINK) getString(R.string.graphics_unstable, choice.backend.displayName)
        else choice.backend.displayName
}

fun Context.graphicsDetail(choice: GraphicsChoice): String = getString(
    when (choice) {
        GraphicsChoice.Vulkan -> R.string.graphics_vulkan_detail
        is GraphicsChoice.Backend -> when (choice.backend) {
            GraphicsBackend.LIBHYBRIS -> R.string.graphics_backend_libhybris_detail
            GraphicsBackend.LIBHYBRIS_ZINK -> R.string.graphics_backend_libhybris_zink_detail
            GraphicsBackend.GFXSTREAM -> R.string.graphics_backend_gfxstream_detail
            GraphicsBackend.CPU -> R.string.graphics_backend_cpu_detail
        }
    },
)

/**
 * What can be chosen here (notes/gpu-programs.md): what this APK ships and
 * the GPU can do. Every program gets Vulkan, since TAWC doesn't recognize
 * every Chromium. [chosen] stays in it although it can't run here, so that it
 * can be seen and changed.
 */
fun Context.graphicsChoices(program: Boolean, chosen: GraphicsChoice?): List<GraphicsChoice> {
    val all = EnabledGraphicsBackends.enabled
        .filter { it != GraphicsBackend.LIBHYBRIS_ZINK || ZinkGpu.supported(this) }
        .mapTo(ArrayList<GraphicsChoice>()) { GraphicsChoice.Backend(it) }
    if (program && ChromiumVulkan.supported(this)) all.add(minOf(1, all.size), GraphicsChoice.Vulkan)
    if (chosen != null && chosen !in all) all += chosen
    return all
}
