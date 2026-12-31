package me.phie.tawc.launcher

import android.content.Context
import android.content.pm.PackageManager
import me.phie.tawc.install.EnabledGraphicsBackends
import java.io.File

/**
 * Whether the libhybris+zink Graphics choice can run here
 * (notes/libhybris-zink.md "Per-program opt-in"). The Graphics lists hide
 * it when [supported] is false; a launch falls back to the Settings driver
 * when the distro isn't [ready], and its Display page says so.
 */
internal object ZinkGpu {
    /** `android.hardware.vulkan.version` 1.3.0. Zink needs dynamic
     *  rendering, core in Vulkan 1.3. */
    private const val VULKAN_1_3 = (1 shl 22) or (3 shl 12)

    /** This APK ships the Mesa-Zink stack and the GPU's Vulkan is 1.3+. */
    fun supported(context: Context): Boolean =
        EnabledGraphicsBackends.libhybrisZink &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_3)

    /** The distro has its own Mesa EGL, which the Zink env points glvnd at. */
    fun ready(rootfs: File): Boolean = File(rootfs, "usr/share/glvnd/egl_vendor.d/50_mesa.json").isFile
}
