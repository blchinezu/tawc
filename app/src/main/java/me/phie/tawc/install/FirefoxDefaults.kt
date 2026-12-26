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
 * - Zen: no borders around the page, no top bar in fullscreen, no
 *   developer toolbar over local pages, and windows with their own tabs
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
        // TAWC gives Firefox DMABUFs for WebGL and nothing else: windows can't be made
        // of them, and Android's video encoder isn't reachable from here.
        pref("gfx.webrender.compositor", false);
        pref("media.hardware-video-encoding.enabled", false);
        // The CPU decodes all video here, and AV1 takes it half as long again as VP9.
        // YouTube and others send VP9 or H.264 to a browser without AV1.
        pref("media.av1.enabled", false);
        // Android looks for Wi-Fi login pages itself and says so; this check is a
        // request every minute at first. The pages open as before.
        pref("network.captive-portal-service.enabled", false);
    """.trimIndent() + "\n"

    /**
     * Mali's driver copies each picture of a video once more on a thread of
     * its own when it comes through a pixel buffer: 10% of the CPU work of
     * a 1080p60 video on the tablet. Not measured on other GPUs.
     */
    val MALI_CONTENT = """
        // Hand pictures to the GPU directly, not through a pixel buffer.
        pref("gfx.webrender.pbo-uploads", false);
    """.trimIndent() + "\n"

    private const val ZEN = "opt/zen"

    /**
     * What Zen's own style sheets leave out. Its top bar isn't part of the
     * toolbox Firefox slides away in fullscreen (F11), so it follows the
     * mark Firefox sets for that instead, and comes back the same ways:
     * mouse or finger at the top edge, the address bar's shortcut. With
     * `browser.fullscreen.autohide` off it stays, as in Firefox.
     * A finger rarely starts in the one pixel Firefox watches there.
     *
     * Zen wants its window at least 495 high; above the keyboard of a phone
     * held sideways about 240 are left. With Firefox's own 120 it lays itself
     * out there, and its pages scroll. Its address bar, centered for a height
     * of 333, would stick out at the top.
     *
     * On its first start Zen shows a welcome window of at most 1200 by 720
     * and holds the page to that size, while TAWC's window fills the
     * screen: the third rule lets the page fill it too. Zen sets the size on
     * the element as `!important`; only a user or agent sheet beats that.
     * Its headline doesn't wrap and is wider than a phone held upright.
     *
     * Little Zen, a small window for links from other apps, is Zen's default
     * and no pref: each profile keeps its choice in a file, and one without
     * a choice gets it. The user doesn't want it (2026-12-25).
     *
     * The Library button carries pictures of the last downloads, and a GIF
     * moves there even while hidden: the window then redraws at the
     * display's rate until Zen ends (zen-browser/desktop#17299). It gets
     * the icon of its type instead.
     */
    private const val ZEN_CSS =
        ":root[inFullscreen][fullscreenNavToolboxHidden]:not([inDOMFullscreen], [customizing]) " +
            "#zen-appcontent-navbar-wrapper:not([has-popup-menu], [zen-compact-mode-active]) " +
            "{ height: 0 !important; min-height: 0 !important; overflow: clip !important; opacity: 0 !important; } " +
            "#fullscr-toggler { height: 8px !important; } " +
            "#main-window:not([popup-window]) { min-height: 120px !important; } " +
            "#urlbar[open][zen-floating-urlbar=\"true\"] { top: max(8px, var(--zen-urlbar-top)) !important; } " +
            "#urlbar[open][zen-floating-urlbar=\"true\"] #urlbar-results { max-height: " +
            "min(var(--zen-urlbar-results-max-height), 100vh - 98px) !important; } " +
            ":root[zen-welcome-stage] { min-width: 0 !important; max-width: none !important; " +
            "min-height: 0 !important; max-height: none !important; } " +
            "#zen-welcome-title { max-width: none !important; " +
            "font-size: min(var(--zen-welcome-title-font-size), 9vw) !important; } " +
            ".zen-library-download-badge[style*=\".gif\" i] " +
            "{ background-image: url(\"moz-icon://.gif?size=32\") !important; }"

    /**
     * Zen's extra files, in the order they are written: it doesn't start
     * when the pref names a config file that isn't there. The pref's file
     * is in `defaults/pref`, where files load in reverse name order, so a
     * config the user set up (usually `config-prefs.js`) wins.
     *
     * Windows with their own tabs are the user's wish (2026-12-26). Not with
     * `zen.window-sync.enabled` off: Zen then doesn't start any more once a
     * private window was the last one open (notes/firefox.md "Zen's window
     * sync").
     */
    val ZEN_FILES = listOf(
        "browser/defaults/preferences/tawc-zen.js" to KEPT + """
            // The page up to the edges of the screen; Zen's default is a border of 8.
            pref("zen.theme.content-element-separation", 0);
            // No Little Zen from Ctrl+Alt and a click on a link; see also tawc.cfg.
            pref("zen.little-window.link-activation-method", "none");
            // Each window has its own tabs; only pinned ones, folders and spaces are the
            // same in all. Zen's settings have the switch; see also tawc.cfg.
            pref("zen.window-sync.sync-only-pinned-tabs", true);
        """.trimIndent() + "\n",
        "tawc.cfg" to KEPT + """
            // Hides Zen's top bar in fullscreen and lets its welcome page fill the
            // window, for every profile.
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
            // Links from other apps open as a tab, not in Little Zen, unless that was
            // turned on in this profile's settings (Links).
            try {
              const { classes: C, interfaces: I } = Components;
              const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
              const links = {
                observe(subject, topic) {
                  observers.removeObserver(links, topic);
                  const { gZenSpaceRoutingManager: zen } = ChromeUtils.importESModule(
                    "resource:///modules/zen/spacerouting/ZenSpaceRoutingManager.sys.mjs"
                  );
                  const { IOUtils, PathUtils } = Components.utils.getGlobalForObject(zen);
                  const get = zen.getDefaultExternalRoute.bind(zen);
                  const set = zen.setDefaultExternalRoute.bind(zen);
                  let chosen = false;
                  zen.getDefaultExternalRoute = () => (chosen ? get() : "most-recent-space");
                  zen.setDefaultExternalRoute = route => {
                    chosen = true;
                    set(route);
                  };
                  const file = PathUtils.join(PathUtils.profileDir, "zen-space-routing.jsonlz4");
                  IOUtils.readJSON(file, { decompress: true }).then(
                    data => {
                      chosen ||= typeof data.defaultRouteExternal == "string";
                    },
                    () => {}
                  );
                },
              };
              observers.addObserver(links, "final-ui-startup");
            } catch (e) {
              Components.utils.reportError(e);
            }
            // Each window has its own tabs, except pinned ones (tawc-zen.js). Zen's session
            // code counts on every window having every tab, so some would get lost here.
            try {
              const { classes: C, interfaces: I } = Components;
              const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
              const own = {
                observe(subject, topic) {
                  observers.removeObserver(own, topic);
                  const { ZenSessionStore: zen } = ChromeUtils.importESModule(
                    "resource:///modules/zen/ZenSessionManager.sys.mjs"
                  );
                  const { Services } = Components.utils.getGlobalForObject(zen);
                  const pref = name => Services.prefs.getBoolPref(name, false);
                  const isOn = () => !pref("zen.window-sync.enabled") || pref("zen.window-sync.sync-only-pinned-tabs");
                  const isNormal = w => !w.isPopup && !w.isTaskbarTab && !w.isPrivate && !w.isZenUnsynced;
                  const isBlank = t => (t.entries || []).every(e => /^about:(blank|home|newtab)$/.test(e.url));
                  const wrap = (name, before) => {
                    const zens = zen[name].bind(zen);
                    zen[name] = (state, ...rest) => {
                      let after;
                      try {
                        after = isOn() && state?.windows && before(state);
                      } catch (e) {
                        Components.utils.reportError(e);
                      }
                      const result = zens(state, ...rest);
                      after && after();
                      return result;
                    };
                  };
                  // Windows closed one right after the other, as TAWC and Android do it, come
                  // back together. So does the last one when a private window outlived it.
                  wrap("saveState", state => {
                    const closed = state._closedWindows;
                    const open = state.windows.filter(isNormal);
                    if (!closed || open.some(w => !w.closedAt)) return;
                    let last = Math.min(...open.map(w => w.closedAt));
                    for (const w of closed.filter(isNormal).sort((a, b) => b.closedAt - a.closedAt)) {
                      if (last < Infinity && last - w.closedAt > 10000) break;
                      last = w.closedAt;
                      closed.splice(closed.indexOf(w), 1);
                      state.windows.unshift(w);
                    }
                  });
                  // The first start after all windows had the same tabs: a tab's page was only in
                  // the window that showed it last. The others lose their empty stand-in.
                  wrap("onFileRead", state => {
                    const windows = state.windows.filter(w => isNormal(w) && w.tabs);
                    const real = new Set(windows.flatMap(w => w.tabs.filter(t => !isBlank(t)).map(t => t.zenSyncId)));
                    for (const w of windows) {
                      const selected = w.tabs[w.selected - 1];
                      w.tabs = w.tabs.filter(t => t.pinned || !t.zenSyncId || !isBlank(t) || !real.has(t.zenSyncId));
                      if (selected) w.selected = w.tabs.indexOf(selected) + 1 || w.tabs.length;
                    }
                  });
                  // Set to start without the last tabs, Zen still brings them back when it was
                  // killed, which Android does a lot.
                  wrap("onCrashCheckpoints", state => {
                    const { SessionStartup } = ChromeUtils.importESModule(
                      "moz-src:///browser/components/sessionstore/SessionStartup.sys.mjs"
                    );
                    if (!SessionStartup.previousSessionCrashed || !pref("browser.sessionstore.resume_from_crash")) return;
                    const kept = state.windows.filter(isNormal).map(w => [w, (w.tabs || []).filter(t => !t.pinned)]);
                    return () => {
                      for (const [w, tabs] of kept) if (!w.tabs.some(t => !t.pinned)) w.tabs = [...w.tabs, ...tabs];
                    };
                  });
                  // Zen hides the menus for getting a closed window back (History in its menu).
                  const menus = {
                    observe(window) {
                      if (!isOn()) return;
                      for (const id of ["appMenuRecentlyClosedWindows", "historyUndoWindowMenu"])
                        window.PanelMultiView.getViewNode(window.document, id)?.removeAttribute("hidden");
                    },
                  };
                  observers.addObserver(menus, "browser-delayed-startup-finished");
                },
              };
              observers.addObserver(own, "final-ui-startup");
            } catch (e) {
              Components.utils.reportError(e);
            }
            // No developer toolbar over pages of this device (localhost, 127.0.0.1), like
            // Syncthing's. The site panel in the address bar still has the switch for a site.
            try {
              const { classes: C, interfaces: I } = Components;
              const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
              const local = {
                observe(subject, topic) {
                  observers.removeObserver(local, topic);
                  const { ZenBrowserToolbar: zen, isLocalDevelopmentURI: isLocal } = ChromeUtils.importESModule(
                    "resource:///modules/zen/browsertoolbar/ZenBrowserToolbar.sys.mjs"
                  );
                  const { Services } = Components.utils.getGlobalForObject(zen);
                  const type = "zen-developer-mode";
                  const hide = uri => {
                    if (!isLocal(uri)) return;
                    const { perms } = Services;
                    const site = Services.scriptSecurityManager.createContentPrincipal(uri, {});
                    // Forgotten when Zen ends, unlike a choice made in the panel.
                    if (perms.testPermissionFromPrincipal(site, type) === perms.UNKNOWN_ACTION)
                      perms.addFromPrincipal(site, type, perms.DENY_ACTION, perms.EXPIRE_SESSION);
                  };
                  const before = (name, uris) => {
                    const zens = zen.prototype[name];
                    zen.prototype[name] = function (...args) {
                      try {
                        uris(this.window, args).forEach(hide);
                      } catch (e) {
                        Components.utils.reportError(e);
                      }
                      return zens.apply(this, args);
                    };
                  };
                  before("onLocationChange", (window, args) => [args[2]]);
                  before("observe", window => Array.from(window.gBrowser.tabs, tab => tab.linkedBrowser.currentURI));
                },
              };
              observers.addObserver(local, "final-ui-startup");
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

    private val isMali by lazy {
        File("/vendor/lib64/egl").list().orEmpty().any { it.contains("mali", ignoreCase = true) }
    }

    /** Returns whether anything was written. Blocking. */
    @Synchronized
    fun apply(rootfs: File, mali: Boolean = isMali): Boolean {
        val content = if (mali) BROWSER_CONTENT + MALI_CONTENT else BROWSER_CONTENT
        val plugin = PACKAGES.count { applyTo(File(rootfs, "etc/$it"), "$it.js") }
        val program = PROGRAMS.count { put(File(rootfs, it), PROGRAM_FILE, PROGRAM_CONTENT, replace = false) }
        val browser = PROGRAMS.count { put(File(rootfs, it), BROWSER_FILE, content, replace = true) }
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
        var d = (if (path.startsWith("browser/defaults/")) sharedDir(dir) else null) ?: dir
        for (name in path.split('/').dropLast(1)) {
            d = File(d, name)
            if (!isRealDir(d) && !d.mkdir()) return false
        }
        val file = File(d, File(path).name)
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!replace || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
            if (file.readText() == content) return false
        }
        write(file, content)
        return true
    }

    /** Debian keeps `browser/defaults` in `/usr/share/<name>` and links to it; the only link followed here. */
    private fun sharedDir(dir: File): File? {
        val link = File(dir, "browser/defaults").toPath()
        if (!Files.isSymbolicLink(link)) return null
        if (Files.readSymbolicLink(link).toString() != "../../../share/${dir.name}/browser/defaults") return null
        return File(dir.parentFile!!.parentFile, "share/${dir.name}").takeIf(::isRealDir)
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
