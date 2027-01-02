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
 * - Both: websites as apps, each in its own window ([SITES],
 *   [FIREFOX_FILES]), and what TAWC needs to pause single windows
 *   ([PAGES]).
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
        // Ask TAWC where the phone is when a website wants to know. Without an answer
        // the browser asks Google, which can only guess from the internet address.
        pref("widget.use-xdg-desktop-portal.location", 1);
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
     * A website's own window ([SITES]): only the page in kiosk mode, any
     * size, and the room of the toolbar's gaps for the address. Firefox
     * wants such windows at least 804 wide. The button of its own web apps
     * would make a second tile for the site.
     */
    private const val SITE_CSS =
        ":root[tawc-kiosk]:not([customizing]) :is(#navigator-toolbox, #zen-appcontent-navbar-wrapper) " +
            "{ display: none !important; } " +
            // Firefox's line between its bars and the page.
            ":root[tawc-kiosk] .browserContainer { border: 0 !important; outline: 0 !important; } " +
            ":root[tawc-web] { min-width: 0 !important; min-height: 120px !important; } " +
            ":root[tawc-web] #nav-bar toolbarspring, #taskbar-tabs-button { display: none !important; }"

    /** Websites as apps (notes/launcher.md), for every browser with a `tawc.cfg`. */
    private val SITES = """
        // Websites as apps ("Add website" in TAWC):
        // --tawc-web ID --tawc-bars yes|no [--tawc-raise no] [--tawc-page keep] --new-window URL
        // opens the site in a window of its own, named ID, with this profile's logins. The window is
        // the kind Firefox has for its own web apps. Asked again, that window goes to URL; with
        // --tawc-page keep, URL is another address of the same site, and the page stays the same.
        try {
          const { classes: C, interfaces: I, manager, ID } = Components;
          const web = {
            QueryInterface: ChromeUtils.generateQI(["nsICommandLineHandler", "nsIFactory"]),
            createInstance: iid => web.QueryInterface(iid),
            helpInfo: "",
            handle(cmd) {
              const id = cmd.handleFlagWithParam("tawc-web", false);
              if (!id) return;
              const bars = cmd.handleFlagWithParam("tawc-bars", false) != "no";
              const raise = cmd.handleFlagWithParam("tawc-raise", false) != "no";
              const keep = cmd.handleFlagWithParam("tawc-page", false) == "keep";
              const url = cmd.handleFlagWithParam("new-window", false);
              cmd.preventDefault = true;
              open(id, bars, raise, keep, url);
            },
          };
          // The page AT of the site at FROM, at the site's other address TO: what the two addresses end
          // in alike belongs to the site. Null for a page of another site, like a login.
          const moved = (URL, at, from, to) => {
            const [page, a, b] = [new URL(at), new URL(from), new URL(to)];
            const [p, q] = [a, b].map(u => u.pathname.split("/"));
            while (p.length > 1 && q.length > 1 && p.at(-1) == q.at(-1)) p.pop(), q.pop();
            const [base, other] = [p.join("/"), q.join("/")];
            if (page.origin != a.origin || !(page.pathname + "/").startsWith(base + "/")) return null;
            return b.origin + (other + page.pathname.slice(base.length) || "/") + page.search + page.hash;
          };
          // Sends BROWSER to PAGE, or to START when there is no such page.
          const follow = (browser, page, start, options, observers) => {
            const seen = {
              observe(channel, topic) {
                channel.QueryInterface(I.nsIHttpChannel);
                const id = channel.loadInfo.browsingContextID;
                if (browser.isConnected && (id != browser.browsingContext?.id || !channel.isDocument)) return;
                const mine = browser.isConnected && channel.originalURI.equalsExceptRef(page);
                if (mine && channel.responseStatus >= 300 && channel.responseStatus < 400) return;
                observers.removeObserver(seen, topic);
                if (mine && [404, 410].includes(channel.responseStatus)) browser.loadURI(start, options);
              },
            };
            observers.addObserver(seen, "http-on-examine-response");
            browser.loadURI(page, options);
          };
          const open = (id, bars, raise, keep, url) => {
            const { BrowserWindowTracker: windows } = ChromeUtils.importESModule(
              "resource:///modules/BrowserWindowTracker.sys.mjs"
            );
            const processes = C["@mozilla.org/processtools-service;1"].getService(I.nsIProcessToolsService);
            const { Services, URL } = Components.utils.getGlobalForObject(windows);
            const system = Services.scriptSecurityManager.getSystemPrincipal();
            const root = w => w.document.documentElement;
            for (const w of Services.wm.getEnumerator("navigator:browser")) {
              if (w.closed || root(w).getAttribute("windowclass") != id) continue;
              root(w).toggleAttribute("tawc-kiosk", !bars);
              const last = root(w).getAttribute("tawc-web");
              const browser = w.gBrowser.selectedBrowser;
              const start = Services.io.newURI(url);
              let page = null;
              try {
                if (keep) page = moved(URL, browser.currentURI.spec, last, url);
              } catch (e) {
                Components.utils.reportError(e);
              }
              if (last != url && page) {
                // Back would lead to the address that was just left.
                const loadFlags = I.nsIWebNavigation.LOAD_FLAGS_REPLACE_HISTORY;
                follow(browser, Services.io.newURI(page), start, { triggeringPrincipal: system, loadFlags }, Services.obs);
              } else if (last != url) {
                browser.loadURI(start, { triggeringPrincipal: system });
              }
              root(w).setAttribute("tawc-web", url);
              if (raise) w.focus();
              return;
            }
            const make = (contract, type, data) => {
              const o = C[contract].createInstance(type);
              if (data !== undefined) o.data = data;
              return o;
            };
            const options = make("@mozilla.org/hash-property-bag;1", I.nsIWritablePropertyBag2);
            options.setPropertyAsAString("taskbartab", "tawc-web");
            options.setPropertyAsAString("taskbartabclass", id);
            const args = make("@mozilla.org/array;1", I.nsIMutableArray);
            for (const a of [
              make("@mozilla.org/supports-string;1", I.nsISupportsString, url),
              options, null, null, undefined, undefined, null, null, system,
            ]) args.appendElement(a);
            const win = windows.openWindow({ args, features: "titlebar,toolbar,resizable", all: false });
            // Before the first layout. Marked as a popup, Zen puts the bar on top and leaves its sidebar out.
            win.addEventListener("MozBeforeInitialXULLayout", () => {
              root(win).setAttribute("windowclass", id);
              root(win).setAttribute("popup-window", "true");
              root(win).setAttribute("tawc-web", url);
              root(win).toggleAttribute("tawc-kiosk", !bars);
            }, { once: true, capture: true });
          };
          manager.QueryInterface(I.nsIComponentRegistrar).registerFactory(
            ID("{5e0b7c52-6d0c-4f0e-9d53-7a1c2f7e4b11}"), "TAWC web apps", "@tawc/web;1", web);
          // Before the browser's own handler, which would take --new-window.
          C["@mozilla.org/categorymanager;1"].getService(I.nsICategoryManager)
            .addCategoryEntry("command-line-handler", "a-tawc-web", "@tawc/web;1", false, true);
        } catch (e) {
          Components.utils.reportError(e);
        }
    """.trimIndent() + "\n"

    /**
     * Single windows of a browser can be paused and slowed down while others
     * are used (notes/battery.md "Single windows of a browser"). Only the
     * browser knows which process shows which page, so it tells
     * [me.phie.tawc.battery.BrowserLink], in one line of JSON for each change:
     * numbers and the ids of TAWC's website tiles, no addresses. Nothing here
     * is needed for the browser itself: without TAWC at the other end it is quiet.
     */
    private val PAGES = """
        // Tells TAWC which process shows which window, so that it can pause the pages of hidden windows
        // while another one is used. Only numbers, no addresses.
        try {
          const { classes: C, interfaces: I } = Components;
          const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
          const SOCKET = "/usr/share/tawc/browser.sock";
          const start = () => {
            const { BrowserWindowTracker } = ChromeUtils.importESModule(
              "resource:///modules/BrowserWindowTracker.sys.mjs"
            );
            const { Services } = Components.utils.getGlobalForObject(BrowserWindowTracker);
            const processes = C["@mozilla.org/processtools-service;1"].getService(I.nsIProcessToolsService);
            const pages = new Set(); // of every document in a process of its own
            const ids = new WeakMap(); // windows
            const origins = new Map();
            const asked = new WeakMap(); // windows that were asked to close, and when
            let [nextWindow, nextAsked, out, input, last, queued, slow] = [1, 1, null, null, "", false, null];
            const number = (map, key, next) => map.get(key) ?? (map.set(key, next), next);
            // Extensions and Firefox's own pages serve all windows.
            const isPage = type => /^(web|file)/.test(type) && !type.startsWith("webServiceWorker");
            const windowOf = context => {
              const w = context.topChromeWindow;
              return w?.gBrowser && !w.closed ? w : null;
            };
            const isHidden = w => w.isFullyOccluded || w.windowState == w.STATE_MINIMIZED;
            const inUse = (page, w) => {
              const tab = w.gBrowser.getTabForBrowser(page.browsingContext.top.embedderElement);
              return ["soundplaying", "pictureinpicture", "sharing"].some(a => tab?.hasAttribute(a)) ||
                page.hasActivePeerConnections();
            };
            const describe = () => {
              const windows = all();
              const report = {
                windows: windows.map(w => {
                  if (!ids.has(w)) ids.set(w, nextWindow++);
                  const root = w.document.documentElement;
                  return [ids.get(w), isWeb(w) ? root.getAttribute("windowclass") : "",
                    isHidden(w)];
                }),
                inUse: false,
                pages: [],
              };
              const seen = new Set();
              for (const page of pages) {
                if (page.isClosed) {
                  pages.delete(page);
                  continue;
                }
                if (page.osPid <= 0) continue; // its process is still starting
                const w = windowOf(page.browsingContext);
                // A page kept for "back" has no window; the process of any other one without is needed.
                if (!w && !page.isCurrentGlobal) continue;
                const used = !!w && inUse(page, w);
                report.inUse ||= used;
                // With one normal window there is nothing to tell apart.
                if (windows.length < 2 && !windows.some(isWeb)) continue;
                const origin = number(origins, page.documentPrincipal.origin, origins.size + 1);
                const line = [w ? ids.get(w) : 0, page.osPid, page.browsingContext.group.id, origin, used];
                if (!seen.has("" + line)) report.pages.push(line);
                seen.add("" + line);
              }
              return report;
            };
            const write = text => {
              const bytes = text + "\n";
              if (out.write(bytes, bytes.length) != bytes.length) throw new Error("TAWC doesn't read");
            };
            const send = again => {
              if (!out) return;
              try {
                const text = JSON.stringify(describe());
                if (text == last && !again) return;
                write(text);
                last = text;
              } catch (e) {
                close();
                Components.utils.reportError(e);
              }
            };
            // At the end of this turn: a page may be waiting for a process that stands still.
            const soon = () => {
              if (queued || !out) return;
              queued = true;
              Services.tm.dispatchToMainThread(() => {
                queued = false;
                send();
              });
            };
            const later = () => {
              if (slow || !out) return;
              slow = C["@mozilla.org/timer;1"].createInstance(I.nsITimer);
              slow.initWithCallback(() => { slow = null; send(); }, 1000, I.nsITimer.TYPE_ONE_SHOT);
            };
            const close = () => {
              const [o, i] = [out, input];
              out = input = null;
              for (const s of [o, i]) try { s?.close(); } catch (e) {}
            };
            const read = {
              onInputStreamReady(stream) {
                try {
                  const text = C["@mozilla.org/scriptableinputstream;1"].createInstance(I.nsIScriptableInputStream);
                  text.init(stream);
                  const lines = text.read(stream.available()).split("\n");
                  for (const line of lines) {
                    const [what, id] = line.split(" ");
                    attempt(() => {
                      if (what == "look") send(true);
                      if (what == "close") shut(Number(id));
                      if (what == "reload") reload(Number(id));
                    });
                    // Done or not: TAWC keeps the old page still until now.
                    if (what == "reload") write(JSON.stringify({ reloaded: Number(id) }));
                  }
                  stream.asyncWait(read, 0, 0, Services.tm.mainThread);
                } catch (e) {
                  close(); // TAWC is gone
                }
              },
            };
            const all = () => Array.from(Services.wm.getEnumerator("navigator:browser")).filter(w => w.gBrowser && !w.closed);
            const isWeb = w => w.document.documentElement.hasAttribute("tawc-web");
            // Without asking about unsaved work, also while such a question is open.
            // 0: TAWC can't tell the normal windows apart, so the one that was asked last.
            const shut = id => {
              const w = id ? all().find(w => ids.get(w) == id)
                : all().filter(w => asked.has(w) && !isWeb(w)).sort((a, b) => asked.get(b) - asked.get(a))[0];
              if (!w) return;
              w.skipNextCanClose = true;
              w.close();
            };
            const attempt = f => { try { f(); } catch (e) { Components.utils.reportError(e); } };
            const prefs = Services.prefs.getDefaultBranch("");
            const NO_REUSE = "dom.ipc.disableContentProcessReuse";
            // An empty page in another process, as when a link leads to another site. Returns its pid, -1 if it
            // is still starting. Not in one that other tabs keep busy.
            const move = (browser, remoteType) => {
              const reuse = !prefs.getBoolPref(NO_REUSE, false);
              prefs.setBoolPref(NO_REUSE, true);
              try {
                browser.beforeChangeRemoteness();
                browser.changeRemoteness({ remoteType, switchingInProgressLoad: true });
                browser.finishChangeRemoteness(0);
              } finally {
                if (reuse) prefs.setBoolPref(NO_REUSE, false);
              }
              return browser.frameLoader.remoteTab.osPid;
            };
            const isForm = history => history?.count && history.index >= 0 && history.getEntryAtIndex(history.index).postData;
            // Gives the page a new process and ends the old one, which would first work through all that came
            // in meanwhile. The history and the session's storage stay, and it can't ask whether to leave.
            const renew = (w, browser) => {
              const context = browser.browsingContext;
              const history = context.sessionHistory;
              const [mine, others] = [[], []];
              for (const p of pages) {
                if (!p.isClosed) (p.browsingContext.top.embedderElement == browser ? mine : others).push(p);
              }
              // One with pages of other tabs goes on, and so does one that may run a shared worker for them.
              const needed = new Set(others.flatMap(p => [p.osPid, p.documentPrincipal.origin]));
              const old = new Set(mine.map(p => p.osPid).filter(pid => pid > 0));
              for (const p of mine) if (needed.has(p.osPid) || needed.has(p.documentPrincipal.origin)) old.delete(p.osPid);
              // Pages kept for "back" may be in it.
              history?.evictAllDocumentViewers();
              // What was typed, and how far the page was scrolled. This also starts a load, which ends with the
              // old process: not in one that goes on.
              if (old.has(context.currentWindowGlobal?.osPid) && !isForm(history)) attempt(() => {
                const { formdata, scroll } = JSON.parse(w.SessionStore.getTabState(w.gBrowser.selectedTab));
                if (!formdata && !scroll) return;
                const { SessionStoreHelper } = ChromeUtils.importESModule(
                  "resource://gre/modules/sessionstore/SessionStoreHelper.sys.mjs"
                );
                w.SessionStoreUtils.initializeRestore(context, SessionStoreHelper.buildRestoreData(formdata, scroll));
              });
              let pid = move(browser, browser.remoteType);
              // Firefox stays with the old one while a shared worker runs there, but not for another kind of page.
              if (old.has(pid)) pid = move(browser, "web");
              if (old.has(pid)) return;
              for (const pid of old) processes.kill(pid);
            };
            // A site that was paused loads again, on the page it is on.
            const reload = id => {
              const w = all().find(w => ids.get(w) == id);
              if (!w) return;
              const browser = w.gBrowser.selectedBrowser;
              // A call is over with its page.
              if (Array.from(pages).some(p => !p.isClosed && windowOf(p.browsingContext) == w && inUse(p, w))) return;
              // After a sleep they may be dead without a word from the other side.
              observers.notifyObservers(null, "net:prune-all-connections");
              if (browser.isRemoteBrowser) attempt(() => renew(w, browser));
              // The answer to a form would ask whether to send that again: the site's first page instead.
              const start = w.document.documentElement.getAttribute("tawc-web");
              if (start && isForm(browser.browsingContext.sessionHistory)) {
                const triggeringPrincipal = Services.scriptSecurityManager.getSystemPrincipal();
                browser.loadURI(Services.io.newURI(start), { triggeringPrincipal });
              } else {
                browser.reload();
              }
              // The network may not be back yet after the device slept.
              let seconds = 0;
              const timer = C["@mozilla.org/timer;1"].createInstance(I.nsITimer);
              timer.initWithCallback(() => {
                if (++seconds == 20) {
                  timer.cancel();
                  keep.delete(timer);
                } else if (browser.isConnected && browser.documentURI?.spec.startsWith("about:neterror")) {
                  browser.reload();
                }
              }, 1000, I.nsITimer.TYPE_REPEATING_SLACK);
              keep.add(timer);
            };
            const keep = new Set(); // a timer that nothing holds may be collected
            const connect = () => {
              const file = C["@mozilla.org/file/local;1"].createInstance(I.nsIFile);
              file.initWithPath(SOCKET);
              if (!file.exists()) return;
              const transport = C["@mozilla.org/network/socket-transport-service;1"]
                .getService(I.nsISocketTransportService).createUnixDomainTransport(file);
              out = transport.openOutputStream(0, 65536, 32);
              input = transport.openInputStream(0, 0, 0).QueryInterface(I.nsIAsyncInputStream);
              input.asyncWait(read, 0, 0, Services.tm.mainThread);
            };
            const watch = w => {
              const seenOrHidden = () => {
                soon();
                // The page still runs: what was typed there is kept for [reload].
                if (isWeb(w) && isHidden(w)) w.gBrowser.selectedBrowser.frameLoader?.requestTabStateFlush();
              };
              w.addEventListener("occlusionstatechange", seenOrHidden);
              w.addEventListener("sizemodechange", seenOrHidden);
              w.addEventListener("TabAttrModified", e => {
                if (e.detail.changed.some(a => ["soundplaying", "pictureinpicture", "sharing"].includes(a))) soon();
              });
              w.addEventListener("unload", later);
              w.addEventListener("close", () => asked.set(w, nextAsked++), true);
              soon();
            };
            const seen = {
              observe(subject, topic) {
                try {
                  if (topic == "window-global-created") {
                    if (!isPage(subject.remoteType ?? "")) return;
                    pages.add(subject);
                    soon();
                  } else if (topic == "window-global-destroyed") {
                    if (pages.delete(subject)) later();
                  } else if (topic == "browsing-context-did-set-embedder") {
                    soon(); // also a page that comes back with "back"
                  } else if (topic == "browser-delayed-startup-finished") {
                    watch(subject);
                  } else if (out) {
                    // The browser ends, and waits for every page.
                    write('{"bye":true}');
                  }
                } catch (e) {
                  Components.utils.reportError(e);
                }
              },
            };
            for (const topic of ["window-global-created", "window-global-destroyed", "browsing-context-did-set-embedder",
              "browser-delayed-startup-finished", "quit-application-granted"]) observers.addObserver(seen, topic);
            connect();
          };
          const once = {
            observe(subject, topic) {
              observers.removeObserver(once, topic);
              try {
                start();
              } catch (e) {
                Components.utils.reportError(e);
              }
            },
          };
          observers.addObserver(once, "final-ui-startup");
        } catch (e) {
          Components.utils.reportError(e);
        }
    """.trimIndent() + "\n"

    /** Firefox's `tawc.cfg` beyond [SITES]. */
    private val FIREFOX_CONFIG = """
        // The look of those windows.
        try {
          const { classes: C, interfaces: I } = Components;
          const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
          const css = '@-moz-document url("chrome://browser/content/browser.xhtml") { $SITE_CSS }';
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
        // Firefox counts a site's window as another open one: its last normal window would not come back
        // when opened again, and pinned tabs would be gone when a site was opened first. Zen keeps both.
        try {
          const { classes: C, interfaces: I } = Components;
          const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
          const wm = C["@mozilla.org/appshell/window-mediator;1"].getService(I.nsIWindowMediator);
          const has = (w, name) => w.document.documentElement.hasAttribute(name);
          const isNormal = w =>
            !w.closed && w.toolbar.visible && !has(w, "tawc-web") && !has(w, "privatebrowsingmode");
          const windows = w => Array.from(wm.getEnumerator("navigator:browser")).filter(o => o != w && !o.closed);
          const load = name => {
            const file = "sessionstore/" + name + ".sys.mjs";
            try {
              return ChromeUtils.importESModule("moz-src:///browser/components/" + file)[name];
            } catch (e) {
              return ChromeUtils.importESModule("resource:///modules/" + file)[name];
            }
          };
          const pinned = list =>
            list.map(o => ({ tabs: (o.tabs || []).filter(t => t.pinned) })).filter(o => o.tabs.length);
          let first = true;
          let waiting = []; // the pinned tabs of a session that started with a site
          let closed = false; // the last normal window was closed, sites stayed
          const bringBack = w => {
            const store = load("SessionStore");
            let list = waiting;
            if (closed) {
              const index = store.getClosedWindowData().findIndex(o => !o.isPopup);
              if (index >= 0) {
                list = [JSON.parse(JSON.stringify(store.getClosedWindowData()[index]))];
                if (load("SessionStartup").isAutomaticRestoreEnabled()) store.forgetClosedWindow(index);
                else list = pinned(list);
              }
            }
            waiting = [];
            closed = false;
            if (!list.length) return;
            const start = C["@mozilla.org/browser/clh;1"].getService(I.nsIBrowserHandler).defaultArgs;
            const plain = !w.arguments || !w.arguments[0] || w.arguments[0] == start;
            store.setWindowState(w, { windows: list }, plain && list.some(o => o.tabs.some(t => !t.pinned)));
          };
          const keep = {
            observe(w, topic) {
              try {
                if (topic == "browser-window-before-show") {
                  if (first && has(w, "tawc-web")) {
                    const startup = load("SessionStartup");
                    startup.onceInitialized.then(() => {
                      if (startup.sessionType == startup.DEFER_SESSION && startup.state)
                        waiting = pinned(JSON.parse(JSON.stringify(startup.state.windows || [])));
                    });
                  }
                  first = false;
                } else if (isNormal(w)) {
                  if (!windows(w).some(isNormal)) bringBack(w);
                  w.addEventListener("unload", e => {
                    const left = windows(w);
                    if (e.target == w.document && left.length && !left.some(isNormal)) closed = true;
                  });
                }
              } catch (e) {
                Components.utils.reportError(e);
              }
            },
          };
          observers.addObserver(keep, "browser-window-before-show");
          observers.addObserver(keep, "browser-delayed-startup-finished");
        } catch (e) {
          Components.utils.reportError(e);
        }
    """.trimIndent() + "\n"

    private val CONFIG_PREFS = KEPT + """
        pref("general.config.filename", "tawc.cfg");
        pref("general.config.obscure_value", 0);
        pref("general.config.sandbox_enabled", false);
    """.trimIndent() + "\n"

    private val FIREFOXES = listOf("usr/lib/firefox", "usr/lib/firefox-esr")

    /** Firefox's extra files, like [ZEN_FILES]. */
    val FIREFOX_FILES = listOf(
        "tawc.cfg" to KEPT + SITES + PAGES + FIREFOX_CONFIG,
        "defaults/pref/tawc-config.js" to CONFIG_PREFS,
    )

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
            // Websites opened as apps from TAWC (tawc.cfg): with this on, the last tabs come
            // back when Zen's own window was closed before a site's.
            pref("browser.taskbarTabs.enabled", true);
        """.trimIndent() + "\n",
        "tawc.cfg" to KEPT + """
            // Hides Zen's top bar in fullscreen and lets its welcome page fill the
            // window, for every profile.
            try {
              const { classes: C, interfaces: I } = Components;
              const observers = C["@mozilla.org/observer-service;1"].getService(I.nsIObserverService);
              const css = '@-moz-document url("chrome://browser/content/browser.xhtml") { $ZEN_CSS $SITE_CSS }';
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
        """.trimIndent() + "\n" + SITES + PAGES,
        "defaults/pref/tawc-config.js" to CONFIG_PREFS,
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
        val zen = putAll(File(rootfs, ZEN), ZEN_FILES)
        val firefox = FIREFOXES.map { File(rootfs, it) }.count { !hasOwnConfig(it) && putAll(it, FIREFOX_FILES) }
        return zen || plugin + program + browser + firefox > 0
    }

    /** The user (or a company) set up a config file for this Firefox, and there can be only one. */
    private fun hasOwnConfig(dir: File): Boolean =
        File(dir, "defaults/pref").listFiles().orEmpty().any {
            it.name.endsWith(".js") && it.name != "tawc-config.js" &&
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) && "general.config.filename" in it.readText()
        }

    /** Whether any of [files] was written. */
    private fun putAll(dir: File, files: List<Pair<String, String>>): Boolean {
        var wrote = false
        for ((path, content) in files) {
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
