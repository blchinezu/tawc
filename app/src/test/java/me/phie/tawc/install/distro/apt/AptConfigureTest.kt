package me.phie.tawc.install.distro.apt

import android.content.Context
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.install.BootstrapFormat
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.MethodResult
import me.phie.tawc.install.distro.debian.DebianSidAarch64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** What the configure script leaves in a rootfs, run for real by the host's `sh`. */
class AptConfigureTest {
    private val rootfs: File = Files.createTempDirectory("apt-configure").toFile()

    @After
    fun tearDown() {
        rootfs.deleteRecursively()
    }

    private object HostShell : InstallationMethod {
        override val key = "host"
        override val displayName = "host"
        override val requiresRoot = false
        override fun isAvailable(context: Context) = true
        override fun runOutside(script: String, onLine: ((String) -> Unit)?): MethodResult {
            val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return MethodResult(p.waitFor(), out)
        }
        override fun startInside(rootfs: String, command: String?, graphics: GraphicsBackend?): Process =
            throw UnsupportedOperationException()
        override fun extractBootstrap(
            tarball: File,
            rootfs: String,
            format: BootstrapFormat,
            stripPrefix: String?,
            tempFifo: File,
            unneeded: List<String>,
            onLine: (String) -> Unit,
        ) = throw UnsupportedOperationException()
    }

    /** Else apt keeps the image's copy, and stops when that one has expired. */
    @Test
    fun theImagesPackageListsAreGone() {
        val inRelease = File(rootfs, "var/lib/apt/lists/deb.debian.org_debian_dists_sid_InRelease")
        inRelease.parentFile!!.mkdirs()
        inRelease.writeText("Valid-Until: Thu, 24 Dec 2026 20:14:57 UTC\n")
        File(rootfs, "etc").mkdirs()
        val states = File(rootfs, "var/lib/apt/extended_states").apply { writeText("x") }

        DebianSidAarch64.configure(HostShell, rootfs.path, null) {}

        assertFalse(inRelease.exists())
        assertEquals("x", states.readText())
        assertTrue(File(rootfs, AptCommon.SOURCES_FILE).readText().contains("URIs: http://deb.debian.org/debian"))
    }
}
