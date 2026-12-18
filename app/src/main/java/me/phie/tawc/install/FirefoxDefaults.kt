package me.phie.tawc.install

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Turns Firefox's OpenH264 plugin back on where the distro's package
 * turned it off (Debian's firefox and firefox-esr). It is the only H.264
 * encoder Firefox has for calls here, and without it a site like Teams
 * gets no picture from the camera (notes/firefox.md "OpenH264"). Runs on
 * every spawn, so it also covers a Firefox installed by hand.
 */
internal object FirefoxDefaults {
    /** Debian's config dirs under `/etc`, each holding `<name>.js`. */
    private val PACKAGES = listOf("firefox", "firefox-esr")

    /** These dirs load in reverse name order, so it must sort before `firefox.js` to win. */
    const val FILE = "00-tawc.js"

    private val DISABLED =
        Regex("""^\s*pref\("media\.gmp-gmpopenh264\.enabled",\s*false\b""", RegexOption.MULTILINE)

    val CONTENT = """
        // Written by TAWC when missing; your edits here stay, and about:config wins over it.
        // Debian turns off OpenH264, the only H.264 encoder Firefox has for calls:
        // without it, sites like Teams get no picture from the camera.
        pref("media.gmp-gmpopenh264.enabled", true);
        // Look for the plugin at each start, not once a day: a profile that looked
        // before it was turned on would go without it until tomorrow.
        pref("media.gmp-manager.secondsBetweenChecks", 600);
    """.trimIndent() + "\n"

    /** Returns whether anything was written. Blocking. */
    @Synchronized
    fun apply(rootfs: File): Boolean = PACKAGES.count { applyTo(File(rootfs, "etc/$it"), "$it.js") } > 0

    private fun applyTo(dir: File, distroFile: String): Boolean {
        val ours = File(dir, FILE).toPath()
        if (Files.exists(ours, LinkOption.NOFOLLOW_LINKS)) return false
        val theirs = File(dir, distroFile).toPath()
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        if (!Files.isRegularFile(theirs, LinkOption.NOFOLLOW_LINKS)) return false
        if (!DISABLED.containsMatchIn(theirs.toFile().readText())) return false
        val tmp = File(dir, ".$FILE.tawc-new")
        tmp.writeText(CONTENT)
        Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        Files.move(tmp.toPath(), ours, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return true
    }
}
