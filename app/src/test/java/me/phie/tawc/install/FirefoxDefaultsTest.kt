package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FirefoxDefaultsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val debian = """
        pref("browser.shell.checkDefaultBrowser", false);

        // Disable openh264.
        pref("media.gmp-gmpopenh264.enabled", false);
    """.trimIndent() + "\n"

    private fun rootfs(vararg packages: String, config: String = debian): File {
        val r = tmp.newFolder()
        File(r, "etc").mkdirs()
        for (p in packages) File(r, "etc/$p/$p.js").apply { parentFile!!.mkdirs() }.writeText(config)
        return r
    }

    private fun ours(r: File, pkg: String = "firefox") = File(r, "etc/$pkg/${FirefoxDefaults.FILE}")

    @Test
    fun turnsThePluginOnWhereDebianTurnedItOff() {
        val r = rootfs("firefox", "firefox-esr")
        assertTrue(FirefoxDefaults.apply(r))
        for (p in listOf("firefox", "firefox-esr")) {
            assertTrue(ours(r, p).readText().contains("\npref(\"media.gmp-gmpopenh264.enabled\", true);\n"))
            assertEquals(debian, File(r, "etc/$p/$p.js").readText())
            assertEquals(setOf("$p.js", FirefoxDefaults.FILE), File(r, "etc/$p").list()!!.toSet())
        }
        assertFalse(FirefoxDefaults.apply(r))
    }

    @Test
    fun sortsBeforeTheDistrosFile() {
        assertTrue(FirefoxDefaults.FILE < "firefox.js" && FirefoxDefaults.FILE < "firefox-esr.js")
    }

    @Test
    fun nothingWithoutFirefox() {
        val r = rootfs()
        assertFalse(FirefoxDefaults.apply(r))
        assertFalse(File(r, "etc/firefox").exists())
    }

    @Test
    fun nothingWhereThePluginIsNotTurnedOff() {
        val line = "pref(\"media.gmp-gmpopenh264.enabled\", false);"
        val configs = listOf(
            "",
            debian.replace(line, ""),
            debian.replace(line, "// $line"),
            debian.replace(line, "pref(\"media.gmp-gmpopenh264.enabled\", true);"),
        )
        for (config in configs) {
            val r = rootfs("firefox", config = config)
            assertFalse(FirefoxDefaults.apply(r))
            assertFalse(ours(r).exists())
        }
    }

    @Test
    fun anEditedFileIsLeftAlone() {
        val r = rootfs("firefox")
        FirefoxDefaults.apply(r)
        ours(r).writeText("")
        assertFalse(FirefoxDefaults.apply(r))
        assertEquals("", ours(r).readText())
    }
}
