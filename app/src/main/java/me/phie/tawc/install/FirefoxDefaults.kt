package me.phie.tawc.install

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Defaults TAWC gives Firefox and Zen (notes/firefox.md "Defaults TAWC
 * adds"). Runs on every spawn, so it also covers browsers installed by
 * hand or by an older TAWC.
 *
 * - OpenH264 back on where the distro's package turned it off (Debian's
 *   firefox and firefox-esr). It is the only H.264 encoder Firefox has
 *   for calls here, and without it a site like Teams gets no picture
 *   from the camera.
 * - Compiled shaders kept on disk ([PROGRAM_FILE]).
 * - Less memory ([BROWSER_FILE], the place for further prefs that both
 *   browsers get).
 * - Zen: no borders around the page, and no top bar in fullscreen
 *   ([ZEN_FILES]).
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

    /** Where the browsers themselves live; each has a `libxul.so`. */
    private val PROGRAMS = listOf("usr/lib/firefox", "usr/lib/firefox-esr", "opt/zen")

    /** In a program's dir: read after the browser's own defaults. */
    const val PROGRAM_FILE = "browser/defaults/preferences/tawc.js"

    val PROGRAM_CONTENT = """
        // Written by TAWC when missing; about:config wins over it.
        // Keep compiled shaders on disk: about 0.3 s sooner to the first paint on a
        // warm start. Firefox turns this on by itself only on Windows and Android.
        pref("gfx.webrender.program-binary-disk", true);
    """.trimIndent() + "\n"

    private const val KEPT = "// Written by TAWC, which also puts it back: change things in about:config, it wins.\n"

    /** Next to [PROGRAM_FILE], but rewritten when it differs, so what is added here reaches every install. */
    const val BROWSER_FILE = "browser/defaults/preferences/tawc-browser.js"

    /**
     * The level at which tabs go: Firefox's own is 5% of the memory, but
     * by then Android has closed its other apps and may go on with TAWC.
     * It looks every 5 s while the browser is being used
     * (`AvailableMemoryWatcherLinux.cpp`), and `/proc/meminfo` in the
     * guest is Android's.
     */
    val BROWSER_CONTENT = KEPT + """
        // When memory runs low, unload tabs not looked at for 10 minutes, one after
        // the other; they load again when opened. Never one with sound or a call, or
        // in a private window. Firefox does this by itself only on Windows and Mac.
        pref("browser.tabs.unloadOnLowMemory", true);
        // Low: less than this much of the memory (in percent) is available.
        pref("browser.low_commit_space_threshold_percent", 10);
        // Processes kept ready for the next site: 1 as on Android, not 3.
        pref("dom.ipc.processPrelaunch.fission.number", 1);
    """.trimIndent() + "\n"

    private const val ZEN = "opt/zen"

    /**
     * What Zen's own style sheets leave out. Its top bar isn't part of the
     * toolbox Firefox slides away in fullscreen (F11), so it follows the
     * mark Firefox sets for that instead, and comes back the same ways:
     * mouse or finger at the top edge, the address bar's shortcut. With
     * `browser.fullscreen.autohide` off it stays, as in Firefox.
     * A finger rarely starts in the one pixel Firefox watches there.
     */
    private const val ZEN_CSS =
        ":root[inFullscreen][fullscreenNavToolboxHidden]:not([inDOMFullscreen], [customizing]) " +
            "#zen-appcontent-navbar-wrapper:not([has-popup-menu], [zen-compact-mode-active]) " +
            "{ height: 0 !important; min-height: 0 !important; overflow: clip !important; opacity: 0 !important; } " +
            "#fullscr-toggler { height: 8px !important; }"

    /**
     * Zen's extra files, in the order they are written: it doesn't start
     * when the pref names a config file that isn't there. The pref's file
     * is in `defaults/pref`, where files load in reverse name order, so a
     * config the user set up (usually `config-prefs.js`) wins.
     */
    val ZEN_FILES = listOf(
        "browser/defaults/preferences/tawc-zen.js" to KEPT + """
            // The page up to the edges of the screen; Zen's default is a border of 8.
            pref("zen.theme.content-element-separation", 0);
        """.trimIndent() + "\n",
        "tawc.cfg" to KEPT + """
            // Hides Zen's top bar in fullscreen, for every profile.
            try {
              const { classes: C, interfaces: I } = Components;
              const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
              const css = '@-moz-document url("chrome://browser/content/browser.xhtml") { $ZEN_CSS }';
              const add = {
                observe(subject, topic) {
                  observers.removeObserver(add, topic);
                  const sheets = C["@mozilla.org/content/style-sheet-service;1"].getService(I.nsIStyleSheetService);
                  const io = C["@mozilla.org/network/io-service;1"].getService(I.nsIIOService);
                  sheets.loadAndRegisterSheet(io.newURI("data:text/css," + encodeURIComponent(css)), sheets.USER_SHEET);
                },
              };
              observers.addObserver(add, "final-ui-startup");
            } catch (e) {
              Components.utils.reportError(e);
            }
        """.trimIndent() + "\n",
        "defaults/pref/tawc-config.js" to KEPT + """
            pref("general.config.filename", "tawc.cfg");
            pref("general.config.obscure_value", 0);
            pref("general.config.sandbox_enabled", false);
        """.trimIndent() + "\n",
    )

    /** Returns whether anything was written. Blocking. */
    @Synchronized
    fun apply(rootfs: File): Boolean {
        val plugin = PACKAGES.count { applyTo(File(rootfs, "etc/$it"), "$it.js") }
        val program = PROGRAMS.count { put(File(rootfs, it), PROGRAM_FILE, PROGRAM_CONTENT, replace = false) }
        val browser = PROGRAMS.count { put(File(rootfs, it), BROWSER_FILE, BROWSER_CONTENT, replace = true) }
        val zen = applyToZen(File(rootfs, ZEN))
        return zen || plugin + program + browser > 0
    }

    private fun applyToZen(dir: File): Boolean {
        var wrote = false
        for ((path, content) in ZEN_FILES) {
            if (put(dir, path, content, replace = true)) wrote = true
            // Each needs the ones before it.
            else if (!isOurs(File(dir, path), content)) break
        }
        return wrote
    }

    private fun isOurs(file: File, content: String): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.readText() == content

    /** Writes [path] in a browser's own dir when it's missing or, with [replace], different. */
    private fun put(dir: File, path: String, content: String, replace: Boolean): Boolean {
        if (!isRealDir(dir)) return false
        if (!Files.isRegularFile(File(dir, "libxul.so").toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        // Step by step, so a link in the guest can't lead out of it.
        var d = dir
        for (name in path.split('/').dropLast(1)) {
            d = File(d, name)
            if (!isRealDir(d) && !d.mkdir()) return false
        }
        val file = File(dir, path)
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!replace || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
            if (file.readText() == content) return false
        }
        write(file, content)
        return true
    }

    private fun isRealDir(dir: File): Boolean = Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun write(file: File, content: String) {
        val tmp = File(file.parentFile, ".${file.name}.tawc-new")
        tmp.writeText(content)
        Files.setPosixFilePermissions(tmp.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun applyTo(dir: File, distroFile: String): Boolean {
        val ours = File(dir, FILE)
        if (Files.exists(ours.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        val theirs = File(dir, distroFile).toPath()
        if (!isRealDir(dir)) return false
        if (!Files.isRegularFile(theirs, LinkOption.NOFOLLOW_LINKS)) return false
        if (!DISABLED.containsMatchIn(theirs.toFile().readText())) return false
        write(ours, CONTENT)
        return true
    }
}
