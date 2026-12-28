package me.phie.tawc.launcher

import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** [WebApp]: addresses, the choice of browser and the command. */
class WebAppTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(id: String, browser: Boolean = true, hidden: Boolean = false, web: WebApp? = null) = LauncherEntry(
        id = id, name = id, comment = "", exec = id, terminal = false, iconPath = "", browser = browser, hidden = hidden, web = web,
    )

    @Test
    fun theVpnAddressOnlyOnAVpn() {
        val both = WebApp("https://a.example/", vpnUrl = "http://10.0.0.2/")
        assertEquals("https://a.example/", both.address(onVpn = false))
        assertEquals("http://10.0.0.2/", both.address(onVpn = true))
        assertEquals("https://a.example/", WebApp("https://a.example/").address(onVpn = true))
    }

    @Test
    fun typedAddressesBecomeWholeOnes() {
        assertEquals("https://github.com", WebApp.normalize(" github.com "))
        assertEquals("https://github.com/a?b=c#d", WebApp.normalize("github.com/a?b=c#d"))
        assertEquals("http://plain.example/", WebApp.normalize("http://plain.example/"))
        assertEquals("HTTPS://Up.example", WebApp.normalize("HTTPS://Up.example"))
        // What usually has no certificate.
        assertEquals("http://192.168.0.10:8080/x", WebApp.normalize("192.168.0.10:8080/x"))
        assertEquals("http://localhost:3000", WebApp.normalize("localhost:3000"))
        assertEquals("http://nas", WebApp.normalize("nas"))
        assertEquals("http://nas.local/ui", WebApp.normalize("nas.local/ui"))
        assertEquals("http://[fd00::1]:80/", WebApp.normalize("[fd00::1]:80/"))
        assertEquals("https://192.168.0.10/", WebApp.normalize("https://192.168.0.10/"))
    }

    @Test
    fun whatIsNoAddressIsRefused() {
        for (bad in listOf("", "  ", "two words.com", "javascript://x", "file:///etc/passwd", "ftp://a.example", "https://", "--flag\nx", "/", "?")) {
            assertNull(bad, WebApp.normalize(bad))
        }
    }

    @Test
    fun hostsAndNames() {
        assertEquals("mail.example.com", WebApp.hostOf("https://user:pw@Mail.Example.com:8443/x"))
        assertEquals("[fd00::1]", WebApp.hostOf("http://[fd00::1]:80/"))
        assertEquals("example.com", WebApp.nameFor("https://www.example.com/a"))
    }

    @Test
    fun whatNeedsNoNetwork() {
        for (url in listOf("", "http://localhost:3000/", "http://127.0.0.1:8384/", "http://[::1]/")) assertTrue(url, WebApp(url).isLocal)
        for (url in listOf("http://192.168.0.10/", "http://nas/", "https://localhost.example/")) assertFalse(url, WebApp(url).isLocal)
    }

    @Test
    fun storesAndReadsBack() {
        val full = WebApp("https://a.example/", "http://10.0.0.2/", "zen", kiosk = true, siteIcon = true, reload = true)
        assertEquals(full, WebApp.fromJson(JSONObject(full.toJson().toString())))
        val plain = WebApp("https://a.example/")
        assertEquals("""{"url":"https://a.example/"}""", plain.toJson().toString())
        assertEquals(plain, WebApp.fromJson(plain.toJson()))
        // A store edited by hand can't start anything else.
        assertNull(WebApp.fromJson(JSONObject("""{"url":"javascript:x"}""")))
        // Syncthing's has no address of its own, and here no choice either.
        assertEquals("{}", WebApp("").toJson().toString())
        assertEquals(WebApp(""), WebApp.fromJson(JSONObject("{}")))
        assertNull(WebApp.fromJson(null))
        assertNull(WebApp.fromJson(JSONObject("""{"url":"https://a.example/","vpnUrl":"file:///x"}"""))!!.vpnUrl)

        val fields = EntryFields(name = "A", exec = "x", web = full)
        assertEquals(fields, EntryFields.fromJson(JSONObject(fields.toJson().toString())))
        assertEquals(full, EntryForm.of(fields, terminalDefault = false).shortcut(fields).web)
        assertNull(EntryForm.of(EntryFields(exec = "x"), terminalDefault = false).shortcut(EntryFields()).web)
    }

    @Test
    fun picksTheBrowser() {
        val all = listOf(entry("files", browser = false), entry("chromium"), entry("oldfox", hidden = true), entry("firefox"), entry("zen"))
        fun pick(entries: List<LauncherEntry>, picked: String?, default: String?) = WebApp.browserFor(entries, picked, default) {
            if (it.id == "chromium") WebApp.Kind.CHROMIUM else WebApp.Kind.GECKO
        }?.id
        assertEquals("zen", pick(all, "zen", "chromium"))
        assertEquals("chromium", pick(all, null, "chromium"))
        // By itself one that can do all of it, the first of them, and none that is hidden.
        assertEquals("firefox", pick(all, null, null))
        assertEquals("chromium", pick(all.take(3), null, null))
        assertEquals("oldfox", pick(listOf(all[0], all[2]), null, null))
        // The picked one was uninstalled.
        assertEquals("zen", pick(all, "gone", "zen"))
        assertNull(pick(all.take(1), null, null))
        assertNull(pick(listOf(entry("site", web = WebApp("https://a.example/"))), null, null))
    }

    private fun rootfs(vararg files: String): File = tmp.newFolder().also { r ->
        for (f in files) File(r, f).apply { parentFile!!.mkdirs() }.writeText("")
    }

    @Test
    fun knowsTheKindOfBrowser() {
        assertEquals(WebApp.Kind.GECKO, WebApp.kindOf(rootfs("opt/zen/zen", "opt/zen/libxul.so"), "/opt/zen/zen"))
        assertEquals(WebApp.Kind.GECKO, WebApp.kindOf(rootfs("usr/bin/firefox-esr", "usr/lib/firefox-esr/libxul.so"), "firefox-esr"))
        assertEquals(WebApp.Kind.CHROMIUM, WebApp.kindOf(rootfs("usr/bin/chromium", "usr/lib/chromium/chrome_100_percent.pak"), "chromium"))
        assertEquals(WebApp.Kind.OTHER, WebApp.kindOf(rootfs("usr/bin/epiphany"), "epiphany --new-window"))
        assertEquals(WebApp.Kind.OTHER, WebApp.kindOf(rootfs(), "gone"))
    }

    @Test
    fun theCommandsQuoteTheAddress() {
        val url = "https://a.example/?q='x'&b=\$HOME"
        val quoted = """'https://a.example/?q='\''x'\''&b=${'$'}HOME'"""
        assertEquals(
            "zen --tawc-web 'tawc:app:a' --tawc-bars no --new-window $quoted",
            WebApp.command("zen ", WebApp.Kind.GECKO, "tawc:app:a", url, kiosk = true),
        )
        assertTrue(WebApp.command("zen", WebApp.Kind.GECKO, "tawc:app:a", url, kiosk = false).contains(" --tawc-bars yes "))
        // Following a VPN by itself: the window isn't pulled forward.
        assertEquals(
            "zen --tawc-web 'tawc:app:a' --tawc-bars no --tawc-raise no --new-window $quoted",
            WebApp.command("zen", WebApp.Kind.GECKO, "tawc:app:a", url, kiosk = true, raise = false),
        )
        assertEquals(
            "zen --tawc-web 'tawc:app:a' --tawc-bars no --tawc-page keep --new-window $quoted",
            WebApp.command("zen", WebApp.Kind.GECKO, "tawc:app:a", url, kiosk = true, keepPage = true),
        )
        assertEquals("chromium --app=$quoted", WebApp.command("chromium", WebApp.Kind.CHROMIUM, "x", url, kiosk = true))
        assertEquals("chromium --new-window $quoted", WebApp.command("chromium", WebApp.Kind.CHROMIUM, "x", url, kiosk = false))
        assertEquals("epiphany $quoted", WebApp.command("epiphany", WebApp.Kind.OTHER, "x", url, kiosk = true))
        assertEquals("zen --new-window $quoted", WebApp.plainCommand("zen", WebApp.Kind.GECKO, url))
        assertEquals("xdg-open $quoted", WebApp.plainCommand(null, null, url))
        assertFalse(WebApp.plainCommand("zen", WebApp.Kind.GECKO, url).contains("tawc-web"))
    }

    @Test
    fun anOpenSiteMovesOnlyWhenItWouldOpenDifferently() {
        val site = WebApp("https://a.example", vpnUrl = "http://10.0.0.2", kiosk = true)
        val shown = WebApps.Shown("https://a.example", kiosk = true, browser = "zen")
        assertFalse(shown.differs(site, onVpn = false))
        assertTrue(shown.differs(site, onVpn = true))
        // Without another address a VPN changes nothing; an edit does.
        assertFalse(shown.differs(site.copy(vpnUrl = null), onVpn = true))
        assertTrue(shown.differs(site.copy(url = "https://b.example"), onVpn = false))
        assertTrue(shown.differs(site.copy(kiosk = false), onVpn = false))
    }

    @Test
    fun thePageIsKeptOnlyWhenTheVpnChangedTheAddress() {
        val site = WebApp("https://a.example", vpnUrl = "https://b.example", browser = null, kiosk = true)
        val shown = WebApps.Shown("https://a.example", kiosk = true, browser = "zen")
        assertTrue(shown.isOtherAddress(site, onVpn = true))
        assertFalse(shown.isOtherAddress(site, onVpn = false))
        assertFalse(shown.isOtherAddress(site.copy(vpnUrl = null), onVpn = true))
        // Edited: another site for all TAWC knows.
        assertFalse(shown.isOtherAddress(site.copy(url = "https://c.example"), onVpn = false))
        assertFalse(shown.isOtherAddress(site.copy(url = "https://c.example"), onVpn = true))
    }

    @Test
    fun onlyAVpnTheDistroUsesCounts() {
        assertEquals(true, WebApps.onVpn(own = true, tunnel = true, vpn = true))
        // The tunnel of its own network is up while the phone is offline.
        assertEquals(true, WebApps.onVpn(own = true, tunnel = true, vpn = null))
        // TAWC's tunnel, for other distros.
        assertEquals(false, WebApps.onVpn(own = false, tunnel = true, vpn = true))
        assertEquals(true, WebApps.onVpn(own = false, tunnel = false, vpn = true))
        assertEquals(false, WebApps.onVpn(own = false, tunnel = false, vpn = false))
        assertEquals(null, WebApps.onVpn(own = false, tunnel = false, vpn = null))
    }

    @Test
    fun aSiteOnScreenFollowsOnlyAVpnThatStays() = runBlocking {
        val vpn = MutableStateFlow<Boolean?>(false)
        var checks = 0
        val follower = launch(Dispatchers.Default) { with(WebApps) { vpn.onSettled(200) { checks++ } } }
        suspend fun after(ms: Long, vararg states: Boolean?): Int {
            for (state in states) {
                vpn.value = state
                delay(20)
            }
            delay(ms)
            return checks
        }
        assertEquals("at once when the window comes back", 1, after(60))
        assertEquals("not yet", 1, after(60, true))
        assertEquals("up for good", 2, after(400))
        assertEquals("a short dropout is one change at most", 3, after(400, false, true, false, true))
        assertEquals("no network: the page stays", 3, after(400, null))
        assertEquals("down for good", 4, after(400, false))
        follower.cancelAndJoin()
        vpn.value = true
        delay(300)
        assertEquals("the window is off screen", 4, checks)
    }
}
