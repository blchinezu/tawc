package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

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
                    "pref(\"gfx.webrender.compositor\", false);",
                    "pref(\"media.hardware-video-encoding.enabled\", false);",
                    "pref(\"media.av1.enabled\", false);",
                    "pref(\"network.captive-portal-service.enabled\", false);", "pref(\"widget.use-xdg-desktop-portal.location\", 1);",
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

    /** Debian's packages: `browser/defaults` is a link into `/usr/share`. */
    @Test
    fun debiansLinkedDefaultsAreReached() {
        val r = rootfs()
        program(r, "usr/lib/firefox")
        val shared = File(r, "usr/share/firefox/browser/defaults").apply { mkdirs() }
        val link = File(r, "usr/lib/firefox/browser/defaults").apply { parentFile!!.mkdirs() }.toPath()
        Files.createSymbolicLink(link, Paths.get("../../../share/firefox/browser/defaults"))
        assertTrue(FirefoxDefaults.apply(r))
        assertEquals(FirefoxDefaults.BROWSER_CONTENT, File(shared, "preferences/tawc-browser.js").readText())
        assertEquals(FirefoxDefaults.PROGRAM_CONTENT, File(shared, "preferences/tawc.js").readText())
        assertFalse(FirefoxDefaults.apply(r))

        // Any other link stays unfollowed.
        shared.deleteRecursively()
        Files.delete(link)
        val outside = File(r, "outside").apply { mkdirs() }
        Files.createSymbolicLink(link, outside.toPath())
        FirefoxDefaults.apply(r)
        assertEquals(emptyList<String>(), outside.list()!!.toList())
    }

    @Test
    fun maliGetsItsOwnPrefsAndOthersDont() {
        val r = rootfs()
        val dir = File(r, "opt/zen").apply { mkdirs() }
        File(dir, "libxul.so").writeText("")
        val file = File(dir, FirefoxDefaults.BROWSER_FILE)
        FirefoxDefaults.apply(r, mali = true)
        assertEquals(FirefoxDefaults.BROWSER_CONTENT + FirefoxDefaults.MALI_CONTENT, file.readText())
        assertTrue(FirefoxDefaults.apply(r, mali = false))
        assertEquals(FirefoxDefaults.BROWSER_CONTENT, file.readText())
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
        assertTrue(zenFile(r, 1).readText().contains(":root[zen-welcome-stage] { min-width: 0 !important; max-width: none !important;"))
        // Above a phone's keyboard it lays itself out in what is left.
        assertTrue(zenFile(r, 1).readText().contains("#main-window:not([popup-window]) { min-height: 120px !important; }"))
        assertTrue(zenFile(r, 1).readText().contains("{ top: max(8px, var(--zen-urlbar-top)) !important; }"))
        assertTrue(zenFile(r, 1).readText().contains("#zen-welcome-title { max-width: none !important; font-size: min("))
        assertTrue(zenFile(r, 0).readText().contains("\npref(\"zen.little-window.link-activation-method\", \"none\");\n"))
        assertTrue(zenFile(r, 1).readText().contains("(chosen ? get() : \"most-recent-space\")"))
        assertTrue(zenFile(r, 0).readText().contains("\npref(\"zen.window-sync.sync-only-pinned-tabs\", true);\n"))
        for (hook in listOf("saveState", "onFileRead", "onCrashCheckpoints")) {
            assertTrue(zenFile(r, 1).readText().contains("wrap(\"$hook\", state => {"))
        }
        // The name it is asked for under, next to libxul.so.
        assertTrue(zenFile(r, 2).readText().contains("pref(\"general.config.filename\", \"${zenFile(r, 1).name}\");"))
        assertEquals(File(r, "opt/zen"), zenFile(r, 1).parentFile)
        assertFalse("ZenSessionStore" in File(r, "usr/lib/firefox/tawc.cfg").readText())
        assertFalse(FirefoxDefaults.apply(r))
    }

    @Test
    fun bothOpenWebsitesAsApps() {
        val r = rootfs()
        for (d in listOf("opt/zen", "usr/lib/firefox", "usr/lib/firefox-esr")) program(r, d)
        FirefoxDefaults.apply(r)
        for (d in listOf("opt/zen", "usr/lib/firefox", "usr/lib/firefox-esr")) {
            val cfg = File(r, "$d/tawc.cfg").readText()
            assertTrue(cfg.contains("cmd.handleFlagWithParam(\"tawc-web\", false)"))
            assertTrue(cfg.contains("cmd.handleFlagWithParam(\"tawc-raise\", false)"))
            assertTrue(cfg.contains("cmd.handleFlagWithParam(\"tawc-page\", false)"))
            assertTrue(cfg.contains(":root[tawc-kiosk]"))
            assertTrue(File(r, "$d/defaults/pref/tawc-config.js").readText().contains("\"tawc.cfg\""))
        }
        assertFalse(FirefoxDefaults.apply(r))
    }

    @Test
    fun aFirefoxWithAConfigOfItsOwnKeepsIt() {
        val r = rootfs()
        program(r, "usr/lib/firefox")
        File(r, "usr/lib/firefox/defaults/pref/z.js").apply { parentFile!!.mkdirs() }
            .writeText("pref(\"general.config.filename\", \"mine.cfg\");")
        FirefoxDefaults.apply(r)
        assertFalse(File(r, "usr/lib/firefox/tawc.cfg").exists())
        assertEquals(listOf("z.js"), File(r, "usr/lib/firefox/defaults/pref").list()!!.toList())
    }

    /** The CSS sits in a single-quoted string on one line, and the first line must be a comment. */
    @Test
    fun theConfigFilesAreWellFormed() {
        for (cfg in listOf(FirefoxDefaults.ZEN_FILES[1].second, FirefoxDefaults.FIREFOX_FILES[0].second)) {
            assertTrue(cfg.startsWith("//"))
            val css = cfg.lines().single { "const css = " in it }
            assertEquals(2, css.count { it == '\'' })
            assertTrue(css.endsWith("';"))
            assertEquals(cfg.count { it == '{' }, cfg.count { it == '}' })
            // Which process shows which window (battery/BrowserLink.kt).
            assertTrue("/usr/share/tawc/browser.sock" in cfg)
            assertTrue("write('{\"bye\":true}')" in cfg)
            assertTrue("write(JSON.stringify({ reloaded: Number(id) }))" in cfg)
        }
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
