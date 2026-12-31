package me.phie.tawc.launcher

import me.phie.tawc.GraphicsBackend
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TerminalChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [TileEdit]: what a change on an app's page makes of the store's record. */
class TileEditTest {
    private val firefox = LauncherEntry(
        id = "firefox", name = "Web", comment = "", exec = "firefox", terminal = false,
        iconPath = "", icon = "firefox", source = LauncherEntry.Source.DESKTOP,
        overridden = setOf("name", "env"), packaged = mapOf("name" to "Firefox"),
        env = mapOf("MOZ" to "1"),
    )
    private val own = LauncherEntry("tawc:app:x", "", "", "htop", false, "", source = LauncherEntry.Source.SHORTCUT)
    private val syncthing = LauncherEntry(
        id = "tawc:syncthing", name = "Syncthing", comment = "", exec = "", terminal = false,
        iconPath = "", source = LauncherEntry.Source.BUILTIN, builtin = LauncherEntry.Builtin.SYNCTHING,
    )

    @Test
    fun aProgramKeepsOnlyWhatDiffers() {
        val f = EntryFields(name = "Web", env = mapOf("MOZ" to "1"), hidden = true)
        assertEquals(f, TileEdit.name(firefox, f, "Web"))
        // What it came with, or nothing, drops the change; whitespace doesn't count.
        assertNull(TileEdit.name(firefox, f, " Firefox ").name)
        assertNull(TileEdit.name(firefox, f, "").name)
        assertNull(TileEdit.command(firefox, f, "firefox").exec)
        assertEquals("firefox -P x", TileEdit.command(firefox, f, "firefox -P x ").exec)
        assertEquals(true, TileEdit.terminal(firefox, f, true).terminal)
        assertNull(TileEdit.terminal(firefox, f, false).terminal)
        // Nothing else of the record is touched.
        assertEquals(f.copy(name = "Net"), TileEdit.name(firefox, f, "Net"))
    }

    @Test
    fun anOwnCommandKeepsAll() {
        val f = EntryFields(exec = "htop", terminal = true)
        assertEquals("Top", TileEdit.name(own, f, " Top ").name)
        assertNull(TileEdit.name(own, f, " ").name)
        assertEquals("htop -d 5", TileEdit.command(own, f, " htop -d 5").exec)
        assertEquals(false, TileEdit.terminal(own, f, false).terminal)
        assertEquals("utilities", TileEdit.icon(own, f, " utilities ").icon)
    }

    @Test
    fun anImageReplacesAnIconAndTheOtherWayRound() {
        val image = TileEdit.image(EntryFields(icon = "x"), "web.png", fromSite = false)
        assertEquals(EntryFields(iconFile = "web.png"), image)
        assertEquals(EntryFields(icon = "other"), TileEdit.icon(firefox, image, "other"))
        assertEquals(EntryFields(), TileEdit.icon(firefox, image, "firefox"))
        val site = EntryFields(name = "A", web = WebApp("https://a.example/"))
        assertEquals(true, TileEdit.image(site, "a.png", fromSite = true).web!!.siteIcon)
        assertEquals(false, TileEdit.icon(own, site.copy(web = site.web!!.copy(siteIcon = true)), "globe").web!!.siteIcon)
    }

    @Test
    fun aWebsiteIsNamedAfterItselfUntilItHasAName() {
        val first = TileEdit.web(own, EntryFields(), WebApp("https://a.example/"), "xdg-open https://a.example/")
        assertEquals(WebApp.nameFor("https://a.example/"), first.name)
        val moved = TileEdit.web(own, first, WebApp("https://b.example/"), "xdg-open https://b.example/")
        assertEquals(WebApp.nameFor("https://b.example/"), moved.name)
        val named = TileEdit.web(own, first.copy(name = "Mail"), WebApp("https://b.example/"), "x")
        assertEquals("Mail", named.name)
        assertEquals("x", named.exec)
        assertEquals(WebApp.nameFor("https://b.example/"), TileEdit.name(own, named, "").name)
    }

    @Test
    fun syncthingKeepsOnlyWhatDiffers() {
        assertEquals(EntryFields(), TileEdit.web(syncthing, EntryFields(), WebApp.OWN, "x"))
        val web = WebApp("", browser = "firefox", reload = true)
        val changed = TileEdit.web(syncthing, EntryFields(hidden = true), web, "x")
        assertEquals(EntryFields(web = web, hidden = true), changed)
        // Changed again, it still knows its own name.
        val renamed = syncthing.with(TileEdit.name(syncthing, changed, "Files"), "")
        assertEquals("Files", renamed.name)
        assertEquals("Syncthing", renamed.packagedValue("name"))
        assertNull(TileEdit.name(renamed, changed.copy(name = "Files"), "Syncthing").name)
    }

    @Test
    fun anSshConnectionRunsInATerminal() {
        val ssh = SshTile(SshRoute("ssh me@box"))
        val f = TileEdit.ssh(EntryFields(), ssh)
        assertEquals(EntryFields(name = ssh.defaultName, exec = "ssh -t me@box", terminal = true, ssh = ssh), f)
        assertEquals("Box", TileEdit.ssh(f.copy(name = "Box"), SshTile(SshRoute("ssh me@other"))).name)
    }

    @Test
    fun terminalChoicesThatSayNothingAreGone() {
        val f = TileEdit.term(EntryFields(hidden = true)) { it.copy(keysBar = false) }
        assertEquals(TerminalChoices(keysBar = false), f.term)
        assertEquals(EntryFields(hidden = true), TileEdit.term(f) { it.copy(keysBar = null) })
    }

    @Test
    fun askingAgainNeedsTheLock() {
        assertEquals(EntryFields(locked = true, lockAgain = true), TileEdit.lock(EntryFields(), on = true, again = true))
        assertEquals(EntryFields(locked = true), TileEdit.lock(EntryFields(lockAgain = true), on = true, again = false))
        assertEquals(EntryFields(), TileEdit.lock(EntryFields(locked = true, lockAgain = true), on = false, again = true))
    }

    @Test
    fun environmentRows() {
        val rows = TileEdit.envRows(listOf(" A " to "1", "" to "", "1X" to "2", "B" to "3", "B" to "4", "" to "5"))
        assertEquals(5, rows.size)
        assertEquals(setOf("1X", "B", ""), TileEdit.badEnvNames(rows))
        assertEquals(emptySet<String>(), TileEdit.badEnvNames(listOf("A" to "1", "B" to "")))
        assertEquals(mapOf("A" to "1"), TileEdit.env(EntryFields(), listOf("A" to "1")).env)
        assertNull(TileEdit.env(EntryFields(env = mapOf("A" to "1")), emptyList()).env)
    }

    @Test
    fun keyboardButtonsOfSomePrograms() {
        assertEquals(KeyboardButtonMode.ALWAYS, KeyboardButtonMode.defaultFor("org.remmina.Remmina.desktop", false))
        assertEquals(KeyboardButtonMode.AUTOMATIC, KeyboardButtonMode.defaultFor("firefox.desktop", false))
        // The GTK module serves Chromium; it just connects late.
        assertEquals(KeyboardButtonMode.NEVER, KeyboardButtonMode.defaultFor("chromium.desktop", true))
    }

    @Test
    fun graphicsChoiceKeys() {
        assertEquals(GraphicsChoice.Vulkan, GraphicsChoice.fromKeyOrNull("vulkan"))
        assertEquals("vulkan", GraphicsChoice.Vulkan.key)
        assertEquals("cpu", GraphicsChoice.Backend(GraphicsBackend.CPU).key)
        assertNull(GraphicsChoice.fromKeyOrNull(null))
        assertNull(GraphicsChoice.fromKeyOrNull("no-such-backend"))
    }

    @Test
    fun packagedTerminalReadsTheScannedValue() {
        assertEquals(false, firefox.packagedTerminal)
        assertEquals(true, firefox.copy(terminal = true).packagedTerminal)
        assertEquals(true, firefox.copy(terminal = false, packaged = mapOf("terminal" to "true")).packagedTerminal)
    }
}
