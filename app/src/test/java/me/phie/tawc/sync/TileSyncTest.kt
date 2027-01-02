package me.phie.tawc.sync

import me.phie.tawc.DeskFullscreen
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TerminalChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** [TileSync] between devices that share a folder. */
class TileSyncTest {
    private var clock = 1_000L

    /** The shared folder: each device's items, and icons by hash. */
    private class Folder {
        val files = HashMap<String, Map<String, SyncItem>>()
        val icons = HashMap<String, String>()
    }

    private inner class Device(val name: String, var folder: Folder, var store: LauncherEntries = LauncherEntries()) {
        var state = SyncState("p")
        var joined = false
        var editedAt = 0L
        /** File name to content; the name is made of the content. */
        val icons = HashMap<String, String>()
        var last: TileSync.Result? = null

        fun edit(f: (LauncherEntries) -> LauncherEntries) {
            clock += 10
            editedAt = clock
            store = f(store)
        }

        fun icon(content: String): String = "$content.png".also { icons[it] = content }

        fun sync(): TileSync.Result {
            clock += 10
            val remote = DeviceFile.merge(folder.files.map { (d, i) -> DeviceFile(d, d, "debian-sid", i) })
            val r = TileSync(
                name, clock, editedAt, !joined,
                iconHash = { f -> icons[f]?.let { Json.hash(it) } },
                takeIcon = { h, _ -> folder.icons[h]?.let(::icon) },
            ).merge(store, state.items, state.applied, remote)
            joined = true
            store = r.store
            state = state.copy(items = r.items, applied = r.applied)
            for (c in icons.values) folder.icons[Json.hash(c)] = c
            folder.files[name] = r.items
            last = r
            return r
        }

        fun names() = store.shortcuts.values.map { it.name }.sortedBy { it }
    }

    private fun site(name: String, url: String, icon: String? = null) =
        EntryFields(name = name, exec = "zen $url", iconFile = icon, web = WebApp(url, kiosk = true))

    private fun settle(vararg d: Device) = repeat(3) { d.forEach { it.sync() } }

    @Test
    fun websitesTilesAndChangesReachTheOtherDevice() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        settle(a, b)
        a.edit {
            it.withShortcut("tawc:app:git", site("Git", "https://git.example", a.icon("cat")))
                .withShortcut("tawc:app:top", EntryFields(name = "Top", exec = "htop", terminal = true, env = mapOf("A" to "b")))
                .withOverride("zen", EntryFields(hidden = true, fullscreen = "on", battery = BatterySettings(afterMinutes = 5)))
        }
        settle(a, b)
        assertEquals(a.store.shortcuts, b.store.shortcuts)
        assertEquals("cat", b.icons[b.store.shortcuts.getValue("tawc:app:git").iconFile])
        assertEquals(a.store.overrides, b.store.overrides)

        b.edit { it.withField("tawc:app:git", "name", "Code").withField("zen", "hidden", null) }
        settle(b, a)
        assertEquals("Code", a.store.shortcuts["tawc:app:git"]?.name)
        assertEquals(EntryFields(fullscreen = "on", battery = BatterySettings(afterMinutes = 5)), a.store.overrides["zen"])

        a.edit { it.withoutShortcut("tawc:app:top").reset("zen") }
        settle(a, b)
        assertEquals(listOf("Code"), b.names())
        assertNull(b.store.overrides["zen"])
    }

    /** A new field of a tile lands here: it is synced unless this test says why not. */
    @Test
    fun everySettingOfATileIsSyncedButWhatFitsOneScreen() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        val all = mapOf(
            "name" to "Site", "comment" to "c", "exec" to "zen https://a.example", "terminal" to false, "icon" to "web",
            "iconFile" to a.icon("cat"), "env" to mapOf("A" to "b"), "graphics" to "cpu", "pointer" to "full", "pen" to "finger", "fullscreen" to "on",
            "keepScreenOn" to true, "keyboardAtStart" to true, "zinkGpu" to true, "keyboardButton" to "always",
            "battery" to BatterySettings(afterMinutes = 5),
            "display" to DisplaySettings(80, 1.75f, 2f, 1.25f, 60, true, 1.5f, DeskFullscreen.BARS),
            "web" to WebApp("https://a.example", vpnUrl = "https://b.example", browser = "zen", kiosk = true, siteIcon = true, reload = true),
            "term" to TerminalChoices(hideBars = true), "ssh" to SshTile(SshRoute("ssh box")), "locked" to true, "lockAgain" to true, "group" to "h", "hidden" to true,
        )
        assertEquals(EntryFields.FIELDS.toSet(), all.keys)
        val full = all.entries.fold(EntryFields()) { e, (k, v) -> e.with(k, v) }
        settle(a, b)
        a.edit { it.withShortcut("tawc:app:s", full).withOverride("zen", full) }
        settle(a, b)
        val there = full.copy(display = DisplaySettings(blurRecents = true, deskFullscreen = DeskFullscreen.BARS))
        assertEquals(there, b.store.shortcuts["tawc:app:s"])
        assertEquals(there, b.store.overrides["zen"])

        // Each by itself, both ways, for a tile both have.
        for (k in all.keys - "display" - "name" - "exec") {
            b.edit { it.withField("tawc:app:s", k, null) }
            settle(b, a)
            assertEquals(k, b.store.shortcuts["tawc:app:s"], a.store.shortcuts["tawc:app:s"]?.copy(display = there.display))
            a.edit { it.withField("tawc:app:s", k, all[k]) }
            settle(a, b)
            assertEquals(k, there, b.store.shortcuts["tawc:app:s"])
        }
    }

    @Test
    fun scalesStayOnTheirDevice() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        settle(a, b)
        a.edit { it.withOverride("zen", EntryFields(name = "Z", display = DisplaySettings(guiScale = 1.75f, deskGuiScale = 1.25f, minRate = 60, blurRecents = true))) }
        b.edit { it.withOverride("vlc", EntryFields(display = DisplaySettings(resolution = 80))) }
        settle(a, b)
        assertEquals(EntryFields(name = "Z", display = DisplaySettings(blurRecents = true)), b.store.overrides["zen"])
        assertNull(a.store.overrides["vlc"])
        b.edit { it.withField("zen", "display", DisplaySettings(guiScale = 2f, blurRecents = true)) }
        settle(b, a)
        assertEquals(DisplaySettings(guiScale = 1.75f, deskGuiScale = 1.25f, minRate = 60, blurRecents = true), a.store.overrides["zen"]?.display)
        // Setting the entry back elsewhere leaves this device's own scale.
        a.edit { it.withOverride("zen", EntryFields()) }
        settle(a, b)
        assertEquals(EntryFields(display = DisplaySettings(guiScale = 2f)), b.store.overrides["zen"])
        assertEquals(0, a.last!!.sent.size + b.last!!.sent.size)
    }

    @Test
    fun theFirstSyncPutsBothSidesTogetherAndRemovesNothing() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        a.edit {
            it.withShortcut("tawc:app:git", site("Git", "https://git.example/", a.icon("cat")))
                .withShortcut("tawc:app:gone", site("Gone", "https://gone.example"))
                .withOverride("zen", EntryFields(name = "Z"))
        }
        a.sync()
        a.edit { it.withoutShortcut("tawc:app:gone") }
        a.sync()
        val b = Device("bbbbbb", f)
        b.edit {
            it.withShortcut("tawc:app:hub", site("Hub", "https://git.example").copy(keepScreenOn = true))
                .withShortcut("tawc:app:git", site("Other", "https://other.example"))
                .withOverride("zen", EntryFields(name = "Mine", hidden = true))
                .withOverride("vlc", EntryFields(hidden = true))
        }
        val first = b.sync()
        assertEquals(emptyMap<String, String>(), first.removed)
        settle(a, b)
        // The same site once, as the other device has it, with what only this one had set.
        assertEquals(listOf("Git", "Other"), a.names())
        assertEquals(a.names(), b.names())
        val git = b.store.shortcuts.getValue("tawc:app:hub")
        assertEquals("Git", git.name)
        assertEquals(true, git.keepScreenOn)
        assertEquals("cat", b.icons[git.iconFile])
        assertEquals(true, a.store.shortcuts.values.first { it.name == "Git" }.keepScreenOn)
        assertEquals(EntryFields(name = "Z", hidden = true), a.store.overrides["zen"])
        assertEquals(a.store.overrides, b.store.overrides)
        assertEquals("https://other.example", b.store.shortcuts["tawc:app:git"]?.web?.url)
    }

    @Test
    fun twoTilesWithTheSameIdAreTwoTiles() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        settle(a, b)
        a.edit { it.withShortcut("tawc:app:mail", site("Mail", "https://one.example")) }
        b.edit { it.withShortcut("tawc:app:mail", site("Mail", "https://two.example")) }
        settle(a, b)
        for (d in listOf(a, b)) {
            assertEquals(setOf("https://one.example", "https://two.example"), d.store.shortcuts.values.map { it.web?.url }.toSet())
        }
        assertEquals("https://one.example", a.store.shortcuts["tawc:app:mail"]?.web?.url)
        b.edit { it.withoutShortcut("tawc:app:mail") }
        settle(b, a)
        assertEquals(listOf("https://one.example"), a.store.shortcuts.values.map { it.web?.url })
    }

    @Test
    fun theNewerChangeWins() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        a.edit { it.withShortcut("tawc:app:git", site("Git", "https://git.example")) }
        settle(a, b)
        // Both change it before they see each other.
        b.edit { it.withField("tawc:app:git", "name", "Older") }
        a.edit { it.withField("tawc:app:git", "name", "Newer") }
        settle(b, a)
        assertEquals("Newer", a.names().single())
        assertEquals("Newer", b.names().single())
        // Deleted here, changed there later: it stays.
        a.edit { it.withoutShortcut("tawc:app:git") }
        b.edit { it.withField("tawc:app:git", "name", "Kept") }
        settle(a, b)
        assertEquals(listOf("Kept"), a.names())
        assertEquals(listOf("Kept"), b.names())
    }

    @Test
    fun aDeviceWithItsClockBehindIsHeardToo() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        clock = 1_000_000
        a.edit { it.withShortcut("tawc:app:git", site("Git", "https://git.example")) }
        settle(a, b)
        clock = 5_000
        b.edit { it.withField("tawc:app:git", "name", "Now") }
        settle(b, a)
        assertEquals("Now", a.names().single())
    }

    @Test
    fun anEmptiedFolderIsFilledAgain() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        a.edit { it.withShortcut("tawc:app:git", site("Git", "https://git.example")) }
        settle(a, b)
        f.files.clear()
        f.icons.clear()
        settle(a, b)
        assertEquals(listOf("Git"), a.names())
        assertEquals(listOf("Git"), b.names())
        assertEquals(2, f.files.size)
    }

    @Test
    fun anIconMayArriveLater() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        settle(a, b)
        a.edit { it.withShortcut("tawc:app:git", site("Git", "https://git.example", a.icon("cat"))) }
        a.sync()
        val icons = HashMap(f.icons)
        f.icons.clear()
        b.sync()
        assertNull(b.store.shortcuts["tawc:app:git"]?.iconFile)
        // A change meanwhile doesn't lose it for the others.
        b.edit { it.withField("tawc:app:git", "name", "Hub") }
        b.sync()
        val cat = a.icons.toMap()
        a.icons.clear()
        a.icons.putAll(cat)
        a.sync()
        assertEquals("cat", a.icons[a.store.shortcuts.getValue("tawc:app:git").iconFile])
        f.icons.putAll(icons)
        val r = b.sync()
        assertEquals("cat", b.icons[b.store.shortcuts.getValue("tawc:app:git").iconFile])
        assertEquals(setOf("tawc:app:git"), r.touched)
        assertEquals("Hub", a.names().single())
        assertEquals(emptyList<String>(), b.sync().sent)
    }

    @Test
    fun aBuiltInTileTakesOnlyTheHiding() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        a.joined = true
        val bad = SyncItem(5, "bbbbbb", """{"fields":{"exec":"rm","hidden":true,"iconFile":"../x"}}""")
        f.files["bbbbbb"] = mapOf("change:tawc:tasks" to bad)
        a.sync()
        assertEquals(EntryFields(hidden = true), a.store.overrides["tawc:tasks"])
        assertEquals(emptyList<String>(), a.sync().sent)
    }

    @Test
    fun syncthingsTileTakesItsSettings() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        a.joined = true
        b.joined = true
        val web = WebApp("", browser = "zen", reload = true)
        a.edit { it.withOverride("tawc:syncthing", EntryFields(name = "Files", web = web)) }
        a.sync()
        b.sync()
        assertEquals(EntryFields(name = "Files", web = web), b.store.overrides["tawc:syncthing"])
        a.edit { it.reset("tawc:syncthing") }
        a.sync()
        b.sync()
        assertNull(b.store.overrides["tawc:syncthing"])
        assertEquals(emptyList<String>(), b.sync().sent)
    }

    @Test
    fun howTerminalsLookIsSyncedButNotTheirTextSize() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        val b = Device("bbbbbb", f)
        a.joined = true
        b.joined = true
        val battery = BatterySettings(background = PowerMode.THROTTLED)
        b.edit { it.withOverride("tawc:term", EntryFields(display = DisplaySettings(textScale = 1.5f))) }
        a.edit { it.withOverride("tawc:term", EntryFields(battery = battery, display = DisplaySettings(textScale = 0.8f), term = TerminalChoices(keysBar = false))) }
        val ssh = SshTile(SshRoute("ssh me@box"), SshRoute("ssh box", entry = "ssh me@home"), "screen -dr")
        a.edit { it.withShortcut("tawc:app:box", EntryFields(name = "Box", exec = ssh.plainCommand(), terminal = true, battery = battery, ssh = ssh)) }
        a.sync()
        b.sync()
        assertEquals(
            EntryFields(battery = battery, display = DisplaySettings(textScale = 1.5f), term = TerminalChoices(keysBar = false)),
            b.store.overrides["tawc:term"],
        )
        assertEquals(a.store.shortcuts["tawc:app:box"], b.store.shortcuts["tawc:app:box"])
        assertEquals(emptyList<String>(), b.sync().sent)
    }

    @Test
    fun whatThisVersionDoesNotKnowIsPassedOn() {
        val f = Folder()
        val a = Device("aaaaaa", f)
        a.joined = true
        f.files["bbbbbb"] = mapOf("change:zen" to SyncItem(5, "bbbbbb", """{"fields":{"colour":"red","name":"Z"}}"""))
        a.sync()
        a.edit { it.withField("zen", "name", "Y") }
        a.sync()
        assertTrue(a.state.items.getValue("change:zen").data!!.contains("\"colour\":\"red\""))
        assertFalse(a.state.items.getValue("change:zen").data!!.contains("\"name\":\"Z\""))
    }

    /** Whatever happens in whatever order, all devices end up with the same tiles and stop writing. */
    @Test
    fun devicesAgreeInTheEnd() {
        for (seed in 1..300) {
            val r = Random(seed)
            val f = Folder()
            val devices = listOf("aaaaaa", "bbbbbb", "cccccc").map { Device(it, f) }
            repeat(40) {
                val d = devices[r.nextInt(3)]
                val ids = d.store.shortcuts.keys.toList()
                when (r.nextInt(6)) {
                    0 -> d.edit { s -> r.nextInt(4).let { n -> s.withShortcut(s.newShortcutId("S$n"), site("S$n", "https://s$n.example", if (r.nextBoolean()) d.icon("i$n") else null)) } }
                    1 -> if (ids.isNotEmpty()) d.edit { s -> s.withoutShortcut(ids.random(r)) }
                    2 -> if (ids.isNotEmpty()) d.edit { s -> s.withField(ids.random(r), "name", "N${r.nextInt(5)}") }
                    3 -> d.edit { s -> s.withField("e${r.nextInt(3)}", "hidden", if (r.nextBoolean()) true else null) }
                    else -> d.sync()
                }
            }
            settle(*devices.toTypedArray())
            fun view(d: Device) = d.store.shortcuts.values.map { listOf(it.name, it.web?.url, d.icons[it.iconFile]) }
                .sortedBy { it.toString() } to d.store.overrides
            assertEquals("seed $seed", view(devices[0]), view(devices[1]))
            assertEquals("seed $seed", view(devices[0]), view(devices[2]))
            for (d in devices) {
                val before = d.state
                assertEquals("seed $seed", emptyList<String>(), d.sync().sent)
                assertEquals("seed $seed", before, d.state)
            }
        }
    }
}

private fun LauncherEntries.reset(id: String) = withOverride(id, overrides.getValue(id).reset())
