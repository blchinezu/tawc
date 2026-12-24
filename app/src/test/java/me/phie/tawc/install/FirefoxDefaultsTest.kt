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

    private fun program(r: File, dir: String) = File(r, "$dir/libxul.so").apply { parentFile!!.mkdirs() }.writeText("")

    @Test
    fun keepsShadersOnDiskForEveryBrowser() {
        val r = rootfs()
        val dirs = listOf("usr/lib/firefox", "usr/lib/firefox-esr", "opt/zen")
        for (d in dirs) program(r, d)
        assertTrue(FirefoxDefaults.apply(r))
        for (d in dirs) {
            val text = File(r, "$d/${FirefoxDefaults.PROGRAM_FILE}").readText()
            assertTrue(text.contains("\npref(\"gfx.webrender.program-binary-disk\", true);\n"))
        }
        assertFalse(FirefoxDefaults.apply(r))
    }

    /** Installs that have the shader file from an older TAWC get this one too, and changes to it. */
    @Test
    fun theMemoryDefaultsReachEveryBrowserAndAreKeptUpToDate() {
        val r = rootfs()
        val dirs = listOf("usr/lib/firefox", "usr/lib/firefox-esr", "opt/zen")
        for (d in dirs) program(r, d)
        FirefoxDefaults.apply(r)
        val files = dirs.map { File(r, "$it/${FirefoxDefaults.BROWSER_FILE}") }
        for (f in files) {
            val prefs = f.readLines().filterNot { it.startsWith("//") || it.isBlank() }
            assertEquals(
                listOf(
                    "pref(\"browser.tabs.unloadOnLowMemory\", true);",
                    "pref(\"browser.low_commit_space_threshold_percent\", 10);",
                    "pref(\"dom.ipc.processPrelaunch.fission.number\", 1);",
                ),
                prefs,
            )
        }
        files[0].delete()
        files[2].writeText("older")
        assertTrue(FirefoxDefaults.apply(r))
        for (f in files) assertEquals(FirefoxDefaults.BROWSER_CONTENT, f.readText())
        assertFalse(FirefoxDefaults.apply(r))
    }

    private fun zenFile(r: File, i: Int) = File(r, "opt/zen/${FirefoxDefaults.ZEN_FILES[i].first}")

    @Test
    fun zenGetsItsExtrasAndFirefoxDoesNot() {
        val r = rootfs()
        program(r, "opt/zen")
        program(r, "usr/lib/firefox")
        assertTrue(FirefoxDefaults.apply(r))
        assertTrue(zenFile(r, 0).readText().contains("\npref(\"zen.theme.content-element-separation\", 0);\n"))
        assertTrue(zenFile(r, 1).readText().contains("#zen-appcontent-navbar-wrapper"))
        // The name it is asked for under, next to libxul.so.
        assertTrue(zenFile(r, 2).readText().contains("pref(\"general.config.filename\", \"${zenFile(r, 1).name}\");"))
        assertEquals(File(r, "opt/zen"), zenFile(r, 1).parentFile)
        assertEquals(setOf("libxul.so", "browser"), File(r, "usr/lib/firefox").list()!!.toSet())
        assertFalse(FirefoxDefaults.apply(r))
    }

    /** The CSS sits in a single-quoted string on one line, and the first line must be a comment. */
    @Test
    fun zensConfigFileIsWellFormed() {
        val cfg = FirefoxDefaults.ZEN_FILES[1].second
        assertTrue(cfg.startsWith("//"))
        val css = cfg.lines().single { "const css = " in it }
        assertEquals(2, css.count { it == '\'' })
        assertTrue(css.endsWith("';"))
        assertEquals(cfg.count { it == '{' }, cfg.count { it == '}' })
    }

    @Test
    fun zensExtrasAreKeptUpToDate() {
        val r = rootfs()
        program(r, "opt/zen")
        FirefoxDefaults.apply(r)
        zenFile(r, 1).delete()
        zenFile(r, 0).writeText("older")
        assertTrue(FirefoxDefaults.apply(r))
        FirefoxDefaults.ZEN_FILES.forEachIndexed { i, (_, content) -> assertEquals(content, zenFile(r, i).readText()) }
    }

    /** Zen doesn't start when the config file it is told about is missing. */
    @Test
    fun zenIsNotToldAboutAConfigFileThatIsNotThere() {
        val r = rootfs()
        program(r, "opt/zen")
        zenFile(r, 1).mkdirs()
        FirefoxDefaults.apply(r)
        assertFalse(zenFile(r, 2).exists())
    }

    @Test
    fun programDirsWithoutABrowserStayAsTheyAre() {
        val r = rootfs()
        File(r, "opt/zen").mkdirs()
        assertFalse(FirefoxDefaults.apply(r))
        assertEquals(0, File(r, "opt/zen").list()!!.size)
    }

    @Test
    fun aLinkInTheProgramDirIsNotFollowed() {
        val r = rootfs()
        program(r, "opt/zen")
        val outside = tmp.newFolder()
        java.nio.file.Files.createSymbolicLink(File(r, "opt/zen/browser").toPath(), outside.toPath())
        assertFalse(FirefoxDefaults.apply(r))
        assertEquals(0, outside.list()!!.size)
    }
}
