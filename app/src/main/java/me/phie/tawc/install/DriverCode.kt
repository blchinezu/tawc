package me.phie.tawc.install

import android.os.Build
import me.phie.tawc.BuildConfig
import java.io.File

/**
 * The folder where libhybris keeps the patched code of Android's graphics
 * driver, one copy for all programs of all distros (libhybris's
 * `patch_cache.c`, notes/gpu-strategy.md "Shared driver code"). The first program
 * that uses the GPU fills it.
 */
object DriverCode {
    private const val NAME = "driver-code"
    const val GUEST_DIR = "/usr/share/tawc/$NAME"
    private const val MADE_FOR = "made-for"

    /** Which Android and TAWC the files are from. An update of either leaves files nobody maps any more. */
    private val current get() = "${Build.FINGERPRINT} ${BuildConfig.VERSION_NAME} ${BuildConfig.VERSION_CODE}"

    fun prepare(shareDir: File) = prepare(shareDir, current)

    internal fun prepare(shareDir: File, madeFor: String) {
        val dir = File(shareDir, NAME)
        val note = File(dir, MADE_FOR)
        if (note.isFile && note.readText() == madeFor) return
        dir.listFiles()?.forEach { it.delete() }
        dir.mkdirs()
        note.writeText(madeFor)
    }
}
