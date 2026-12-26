package me.phie.tawc.launcher

import android.content.Context
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.install.TawcrootMethod
import java.io.File
import java.io.IOException

/**
 * TAWC's GTK 4 module (`gtk4lists/`, notes/gtk4-lists.md): long lists
 * scroll without filling rows again that they already have. It lives in the
 * shared dir, where `GTK_PATH` points every GTK 4 program.
 */
internal object Gtk4Lists {
    private const val DIR = "gtk-4.0"
    private const val ASSET = "libtawc-lists.so"

    const val GUEST_GTK_PATH = "${TawcrootMethod.GUEST_TAWC_SHARE_DIR}/$DIR"

    /** The module in the shared dir is this APK's: looked at once per process. */
    @Volatile private var current = false

    fun install(context: Context) {
        // GTK 4 looks for modules in <GTK_PATH>/4.0.0/immodules.
        val dest = File(AppPaths.from(context).shareDir, "$DIR/4.0.0/immodules/$ASSET")
        if (current && dest.isFile) return
        try {
            val abi = android.os.Build.SUPPORTED_ABIS.first()
            val bytes = context.assets.open("gtk4lists/$abi/$ASSET").use { it.readBytes() }
            X11InputMethod.replace(dest, bytes) { dest.isFile && dest.readBytes().contentEquals(bytes) }
            current = true
        } catch (e: IOException) {
            Log.w("tawc-launcher", "gtk4lists: $e")
        }
    }
}
