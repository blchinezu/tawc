package me.phie.tawc.launcher

import me.phie.tawc.GraphicsBackend

/**
 * A program's "Graphics driver" (its Display page, the launch splash's
 * Relaunch): a backend, or [Vulkan], the Chromium-family route
 * (notes/gpu-programs.md). Stored as the entry's `graphics` key; no
 * choice (null) is the default, see [EntryLauncher.gpuRouteFor].
 */
sealed class GraphicsChoice(val key: String) {
    data class Backend(val backend: GraphicsBackend) : GraphicsChoice(backend.key)

    /** ANGLE on Vulkan for Chromium, Chrome and Electron programs. */
    data object Vulkan : GraphicsChoice(VULKAN_KEY)

    companion object {
        const val VULKAN_KEY = "vulkan"

        fun fromKeyOrNull(key: String?): GraphicsChoice? = when (key) {
            null -> null
            VULKAN_KEY -> Vulkan
            else -> GraphicsBackend.fromKeyOrNull(key)?.let(::Backend)
        }

        /**
         * The choice an entry's stored fields mean: [graphics] when set,
         * else the old "GPU (trial)" checkbox [zinkGpu] (1.33 to 1.37),
         * which picked the Chromium route for Chromium-family programs
         * ([chromium]) and Zink for others; unticked on a Chromium-family
         * program it meant the Settings driver ([settings], kept as an
         * explicit choice; null leaves it at Default).
         */
        fun of(graphics: String?, zinkGpu: Boolean?, chromium: Boolean, settings: GraphicsBackend?): GraphicsChoice? =
            fromKeyOrNull(graphics) ?: when (zinkGpu) {
                true -> if (chromium) Vulkan else Backend(GraphicsBackend.LIBHYBRIS_ZINK)
                false -> if (chromium) settings?.let(::Backend) else null
                null -> null
            }
    }
}
