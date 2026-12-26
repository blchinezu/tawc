package me.phie.tawc.launcher

import android.content.Context
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.install.TawcrootMethod
import java.io.File
import java.io.IOException

/**
 * TAWC's GTK 3 input-method module for X11 programs (`imtawc/`,
 * notes/text-input.md "X11 programs"). It lives in the shared dir and is
 * listed in the distro's own GTK 3 module cache, where GTK's `wayland`
 * and `xim` modules are listed too, so `GTK_IM_MODULE=tawc` finds it and
 * a Wayland program started from the X11 one still finds those. GTK 2
 * reads another cache and never sees it. The distro rewrites the cache
 * when GTK or a module changes, which drops the entry; each launch that
 * needs it puts it back.
 *
 * The same file is a plain GTK 3 module that fixes popovers on Wayland
 * (`GTK3_MODULES`, "Popovers" there).
 */
internal object X11InputMethod {
    private const val ASSET = "im-tawc.so"

    /** The module in every rootfs (the shared dir). */
    const val GUEST_MODULE = "${TawcrootMethod.GUEST_TAWC_SHARE_DIR}/gtk-3.0/$ASSET"

    /** GTK's cache: Arch-style first, then Debian's multiarch dirs. */
    internal fun moduleCache(rootfs: File): File? {
        val plain = File(rootfs, "usr/lib/gtk-3.0/3.0.0/immodules.cache")
        if (plain.isFile) return plain
        return File(rootfs, "usr/lib").listFiles()?.sorted()
            ?.map { File(it, "gtk-3.0/3.0.0/immodules.cache") }
            ?.firstOrNull { it.isFile }
    }

    /** [cache] with the module listed, or null when it already is. Its
     *  default languages are none: only GTK_IM_MODULE picks it. */
    internal fun withEntry(cache: String): String? =
        if (cache.contains("\"$GUEST_MODULE\"")) {
            null
        } else {
            cache.trimEnd('\n') + "\n\n\"$GUEST_MODULE\" \n\"tawc\" \"TAWC\" \"gtk30\" \"\" \"\" \n"
        }

    /** The module in the shared dir is this APK's: looked at once per process. */
    @Volatile private var current = false

    /** Installs the module and lists it; false where the distro has no GTK 3. */
    fun install(context: Context, rootfs: File): Boolean = try {
        val dest = File(AppPaths.from(context).shareDir, "gtk-3.0/$ASSET")
        if (!current || !dest.isFile) {
            val abi = android.os.Build.SUPPORTED_ABIS.first()
            val bytes = context.assets.open("imtawc/$abi/$ASSET").use { it.readBytes() }
            replace(dest, bytes) { dest.isFile && dest.readBytes().contentEquals(bytes) }
            current = true
        }
        val cache = moduleCache(rootfs)
        if (cache != null) {
            withEntry(cache.readText())?.let { text -> replace(cache, text.toByteArray()) { false } }
        }
        cache != null
    } catch (e: IOException) {
        Log.w("tawc-launcher", "imtawc: $e")
        false
    }

    /** Write [dest] in one step, unless it is the [same] already. */
    internal fun replace(dest: File, bytes: ByteArray, same: () -> Boolean) {
        if (same()) return
        dest.parentFile?.mkdirs()
        val fresh = File(dest.path + ".tawc-new")
        fresh.writeBytes(bytes)
        fresh.setReadable(true, false)
        if (!fresh.renameTo(dest)) throw IOException("cannot write $dest")
    }
}
