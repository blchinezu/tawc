package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ShaderCachesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun rootfs() = tmp.newFolder().also { File(it, "etc").mkdirs(); File(it, "root").mkdirs() }

    private fun shader(rootfs: File, profile: String) =
        File(rootfs, "$profile/shader-cache/3028e866").apply { parentFile!!.mkdirs(); writeText("code") }

    @Test fun goesOncePerAndroid() {
        val r = rootfs()
        val shaders = listOf(
            "root/.config/zen/abc.Default (release)", "root/.zen/abc.Default", "root/.mozilla/firefox/abc.default",
            "home/me/.config/mozilla/firefox/abc.default-release",
        ).map { shader(r, it) }
        val prefs = File(shaders[0].parentFile!!.parentFile, "prefs.js").apply { writeText("prefs") }
        // No note: from before TAWC wrote it, so nobody knows which driver they are for.
        assertEquals(4, ShaderCaches.dropOld(r, "android 17"))
        assertTrue(shaders.none { it.exists() } && prefs.exists())
        val new = shader(r, "root/.config/zen/abc.Default (release)")
        assertEquals(0, ShaderCaches.dropOld(r, "android 17"))
        assertTrue(new.exists())
        assertEquals(1, ShaderCaches.dropOld(r, "android 18"))
        assertFalse(new.exists())
        assertEquals("android 18", File(r, ShaderCaches.NOTE).readText())
    }

    @Test fun nothingThroughLinks() {
        val outside = tmp.newFolder()
        val kept = File(outside, "p/shader-cache/x").apply { parentFile!!.mkdirs(); writeText("x") }
        val r = rootfs()
        File(r, "root/.config").mkdirs()
        Files.createSymbolicLink(File(r, "root/.config/zen").toPath(), outside.toPath())
        Files.createSymbolicLink(File(r, "home").toPath(), outside.toPath())
        assertEquals(0, ShaderCaches.dropOld(r, "android 17"))
        assertTrue(kept.exists())
    }

    @Test fun worksWithoutABrowser() {
        val r = rootfs()
        assertEquals(0, ShaderCaches.dropOld(r, "android 17"))
        assertEquals("android 17", File(r, ShaderCaches.NOTE).readText())
    }
}
