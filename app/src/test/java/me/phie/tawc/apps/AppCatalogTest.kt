package me.phie.tawc.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AppCatalogTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun app(id: String, category: String = "browsers", needs: List<String> = emptyList(), name: String = id) =
        CatalogApp(id, name, "", category, null, needs, mapOf("debian" to listOf("/usr/bin/$id")), mapOf("debian" to 10),
            setOf("debian"))

    @Test
    fun parsesAppJson() {
        val json = """
            {"name": "Ladybird", "description": "Web browser", "category": "browsers", "tag": "Alpha",
             "needs": ["extra-fonts"], "installed": {"debian": ["/usr/bin/Ladybird"], "arch": ["/usr/bin/ladybird"]},
             "size": {"debian": 320, "arch": 300}}
        """.trimIndent()
        val a = AppCatalog.parse("ladybird", json, setOf("app.json", "icon.png", "debian.sh"))!!
        assertEquals("Ladybird", a.name)
        assertEquals("Alpha", a.tag)
        assertEquals(listOf("extra-fonts"), a.needs)
        assertEquals(320, a.size["debian"])
        assertEquals(setOf("debian"), a.scripts)
        assertEquals(emptyList<String>(), a.desktop)
        assertEquals(false, a.removable)
        assertTrue(a.supports("debian"))
        // A path but no script.
        assertFalse(a.supports("arch"))
        assertNull(AppCatalog.parse("x", """{"description": "no name"}""", setOf("debian.sh")))
    }

    @Test
    fun skipHidesAnAppOnTheNamedDistroOnly() {
        val json = """{"name": "Chromium", "installed": {"debian": ["/usr/bin/chromium"]}, "skip": ["ubuntu"]}"""
        val a = AppCatalog.parse("chromium", json, setOf("app.json", "debian.sh"))!!
        assertEquals(setOf("ubuntu"), a.skip)
        assertTrue(a.supports("debian"))
        assertTrue(a.supports("debian", "debian-sid"))
        assertFalse(a.supports("debian", "ubuntu"))
    }

    @Test
    fun parsesOwnDesktopFilesAndRemoveScript() {
        val json = """{"name": "Zen", "desktop": ["/usr/local/share/applications/zen.desktop"]}"""
        val a = AppCatalog.parse("zen", json, setOf("app.json", "debian.sh", "remove.sh"))!!
        assertEquals(listOf("/usr/local/share/applications/zen.desktop"), a.desktop)
        assertTrue(a.removable)
    }

    @Test
    fun sortsByCategoryThenName() {
        val sorted = AppCatalog.sorted(listOf(app("vlc", "media"), app("zen", "browsers", name = "Zen"), app("ff", "browsers", name = "Firefox")))
        assertEquals(listOf("ff", "zen", "vlc"), sorted.map { it.id })
    }

    @Test
    fun installOrderPutsNeedsFirstAndSkipsInstalled() {
        val apps = listOf(app("extra-fonts", "fonts"), app("firefox", needs = listOf("extra-fonts")), app("vlc", "media"))
        assertEquals(listOf("extra-fonts", "firefox", "vlc"), AppCatalog.installOrder(apps, setOf("vlc", "firefox")))
        assertEquals(listOf("firefox"), AppCatalog.installOrder(apps, setOf("firefox"), installed = setOf("extra-fonts")))
        assertEquals(mapOf("extra-fonts" to listOf("firefox")), AppCatalog.pulledIn(apps, setOf("firefox", "vlc"), emptySet()))
    }

    @Test
    fun commandRunsScriptsThenMarksDone() {
        assertEquals(
            "bash /usr/share/tawc/apps/run.sh debian extra-fonts firefox; __s=\$?; : > /tmp/tawc-install-apps.done; (exit \$__s)",
            AppCatalog.command("debian", listOf("extra-fonts", "firefox")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun commandRejectsOddIds() {
        AppCatalog.command("debian", listOf("x; rm -rf /"))
    }

    @Test
    fun installedCheckDoesNotFollowSymlinks() {
        val rootfs = tmp.newFolder("rootfs")
        val a = app("firefox")
        assertFalse(a.isInstalledIn(rootfs, "debian"))
        File(rootfs, "usr/bin").mkdirs()
        // Absolute guest link: dangling seen from Android, still installed.
        Files.createSymbolicLink(File(rootfs, "usr/bin/firefox").toPath(), File("/usr/lib/firefox/firefox").toPath())
        assertTrue(a.isInstalledIn(rootfs, "debian"))
    }
}
