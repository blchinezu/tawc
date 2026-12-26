package me.phie.tawc.install

import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * The compiled shaders that Firefox and Zen keep in each profile because of
 * [FirefoxDefaults.PROGRAM_FILE]. After an Android update the new graphics
 * driver refuses them, and the browser neither replaces nor deletes them:
 * it compiles everything again on every start. So they go once per Android
 * build, before anything runs in the distro.
 */
internal object ShaderCaches {
    /** Which Android the shaders are from. */
    const val NOTE = "etc/tawc/shaders-for"

    private val BROWSERS = listOf(".mozilla/firefox", ".config/mozilla/firefox", ".zen", ".config/zen")
    private const val CACHE = "shader-cache"

    /** Returns how many folders were emptied. Blocking. */
    @Synchronized
    fun dropOld(rootfs: File, android: String = Build.FINGERPRINT): Int {
        val note = File(rootfs, NOTE)
        // Step by step, so a link in the guest can't lead out of it.
        if (!isRealDir(File(rootfs, "etc"))) return 0
        if (!isRealDir(note.parentFile!!) && !note.parentFile!!.mkdir()) return 0
        if (Files.exists(note.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(note.toPath(), LinkOption.NOFOLLOW_LINKS)) return 0
            if (note.readText() == android) return 0
        }
        val homes = listOf(File(rootfs, "root")) + realDirs(File(rootfs, "home"))
        val dropped = homes.flatMap { home -> BROWSERS.mapNotNull { below(home, it) } }
            .flatMap(::realDirs)
            .map { File(it, CACHE) }.filter(::isRealDir)
            .count { dir -> dir.listFiles().orEmpty().map { it.delete() }.isNotEmpty() }
        note.writeText(android)
        return dropped
    }

    private fun below(home: File, path: String): File? =
        path.split('/').fold(home.takeIf(::isRealDir)) { d, name -> d?.let { File(it, name) }?.takeIf(::isRealDir) }

    private fun realDirs(dir: File): List<File> =
        if (isRealDir(dir)) dir.listFiles().orEmpty().filter(::isRealDir) else emptyList()

    private fun isRealDir(dir: File): Boolean = Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)
}
