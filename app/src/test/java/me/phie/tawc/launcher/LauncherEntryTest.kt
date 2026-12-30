package me.phie.tawc.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LauncherEntry.parseList] against the Rust scanner's JSON shape. */
class LauncherEntryTest {

    @Test
    fun parsesFullEntry() {
        val json = """
            [{
              "id": "firefox",
              "name": "Firefox",
              "comment": "Browse the web",
              "exec": "firefox --new-window",
              "terminal": false,
              "iconPath": "/data/rootfs/usr/share/icons/hicolor/128x128/apps/firefox.png",
              "path": "/data/rootfs/usr/share/applications/firefox.desktop"
            }]
        """.trimIndent()
        val entries = LauncherEntry.parseList(json)
        assertEquals(1, entries.size)
        val e = entries[0]
        assertEquals("firefox", e.id)
        assertEquals("Firefox", e.name)
        assertEquals("firefox --new-window", e.exec)
        assertEquals("/data/rootfs/usr/share/applications/firefox.desktop", e.path)
    }

    @Test
    fun parsesStoreFields() {
        val json = """
            [{
              "id": "firefox", "name": "Web", "exec": "firefox", "terminal": false,
              "icon": "firefox", "iconFile": "web.png", "source": "desktop",
              "overridden": ["name", "iconFile", "graphics"],
              "packaged": {"name": "Firefox", "terminal": false},
              "hidden": true, "env": {"A": "1"}, "graphics": "cpu", "pointer": "",
              "fullscreen": "bars", "keepScreenOn": true, "keyboardAtStart": true, "zinkGpu": true, "browser": true
            }, {"id": "tawc:app:htop", "exec": "htop", "source": "shortcut"}]
        """.trimIndent()
        val (e, s) = LauncherEntry.parseList(json)
        assertEquals(LauncherEntry.Source.DESKTOP, e.source)
        assertEquals(setOf("name", "iconFile", "graphics"), e.overridden)
        assertEquals("Firefox", e.packagedValue("name"))
        assertEquals("false", e.packagedValue("terminal"))
        assertEquals("firefox", e.packagedValue("exec"))
        assertEquals("web.png", e.iconFile)
        assertTrue(e.hidden)
        assertEquals(mapOf("A" to "1"), e.env)
        assertEquals("cpu", e.graphics)
        assertEquals(null, e.pointer)
        assertEquals("bars", e.fullscreen)
        assertEquals(null, s.fullscreen)
        assertTrue(e.keepScreenOn)
        assertTrue(e.keyboardAtStart)
        assertEquals(true, e.zinkGpu)
        assertNull(s.zinkGpu)
        assertTrue(e.browser)
        assertEquals(false, s.keepScreenOn)
        assertEquals(false, s.keyboardAtStart)
        assertEquals(false, s.browser)
        assertEquals(LauncherEntry.Source.SHORTCUT, s.source)
        assertEquals(false, s.hidden)
    }

    @Test
    fun missingPathParsesToEmpty() {
        // Pre-path scanner output (or hand-written test JSON) must not fail.
        val entries = LauncherEntry.parseList("""[{"id": "xterm", "exec": "xterm"}]""")
        assertEquals(1, entries.size)
        assertEquals("", entries[0].path)
    }

    @Test
    fun malformedJsonYieldsEmptyList() {
        assertTrue(LauncherEntry.parseList("not json").isEmpty())
        assertTrue(LauncherEntry.parseList(null).isEmpty())
        assertTrue(LauncherEntry.parseList("").isEmpty())
    }

    private fun entry(id: String, name: String, comment: String = "") =
        LauncherEntry(id, name, comment, exec = id, terminal = false, iconPath = "")

    private fun hide(entries: List<LauncherEntry>, ids: Set<String>) =
        entries.map { if (it.id in ids) it.copy(hidden = true) else it }

    @Test
    fun filterDropsHiddenUnlessShowHidden() {
        val entries = listOf(entry("a", "Alpha"), entry("b", "Beta"))
        assertEquals(
            listOf("b"),
            LauncherEntry.filter(hide(entries, setOf("a")), showHidden = false, query = "").map { it.id },
        )
        assertEquals(
            listOf("a", "b"),
            LauncherEntry.filter(hide(entries, setOf("a")), showHidden = true, query = "").map { it.id },
        )
    }

    @Test
    fun searchFindsHiddenAfterTheOthers() {
        val entries = LauncherEntry.withBuiltins(
            listOf(entry("firefox", "Firefox"), entry("fireworks", "Fireworks"), entry("wf", "WireFire")), builtins,
        )
        val hidden = setOf("firefox")
        assertEquals(
            listOf("fireworks", "wf", "firefox"),
            LauncherEntry.filter(hide(entries, hidden), showHidden = false, query = "fire").map { it.id },
        )
        // In their usual place while all are shown.
        assertEquals(
            listOf("firefox", "fireworks", "wf"),
            LauncherEntry.filter(hide(entries, hidden), showHidden = true, query = "fire").map { it.id },
        )
        assertEquals(
            listOf("firefox"),
            LauncherEntry.filter(hide(entries, hidden), showHidden = false, query = "firefox").map { it.id },
        )
        // A hidden tile matching alone is found too.
        val tasks = LauncherEntry.withBuiltins(listOf(entry("adder", "Adder")), builtins)
        assertEquals(
            listOf("tawc:tasks"),
            LauncherEntry.filter(hide(tasks, setOf("tawc:tasks")), showHidden = false, query = "task").map { it.id },
        )
    }

    @Test
    fun filterRanksNamePrefixMatchesFirst() {
        // Pre-sorted by name like scanner output; the substring match
        // sorts first alphabetically but must rank below the prefix match.
        val entries = listOf(entry("wf", "AwesomeFire"), entry("firefox", "Firefox"))
        assertEquals(
            listOf("firefox", "wf"),
            LauncherEntry.filter(entries, showHidden = false, query = "fire").map { it.id },
        )
    }

    @Test
    fun filterMatchesIdAndCommentCaseInsensitively() {
        val entries = listOf(
            entry("org.gnome.Calculator", "Calculator"),
            entry("editor", "Files", comment = "Browse EVERYTHING"),
            entry("other", "Other"),
        )
        assertEquals(
            listOf("org.gnome.Calculator"),
            LauncherEntry.filter(entries, showHidden = false, query = "gnome").map { it.id },
        )
        assertEquals(
            listOf("editor"),
            LauncherEntry.filter(entries, showHidden = false, query = "everything").map { it.id },
        )
    }

    @Test
    fun filterTrimsQueryWhitespace() {
        val entries = listOf(entry("a", "Alpha"))
        assertEquals(entries, LauncherEntry.filter(entries, showHidden = false, query = "  "))
    }

    private fun builtin(kind: LauncherEntry.Builtin, name: String) =
        LauncherEntry(kind.id, name, "", "", terminal = kind.opensTerminal, iconPath = "", builtin = kind)

    private val builtins = listOf(
        builtin(LauncherEntry.Builtin.TERM, "Terminal"),
        builtin(LauncherEntry.Builtin.TASKS, "Task manager"),
    )

    @Test
    fun builtinsSortByName() {
        val scanned = listOf(entry("firefox", "Firefox"), entry("xterm", "XTerm"))
        assertEquals(
            listOf("firefox", "tawc:tasks", "tawc:term", "xterm"),
            LauncherEntry.withBuiltins(scanned, builtins).map { it.id },
        )
    }

    @Test
    fun builtinsFilterLikeAnyEntry() {
        val all = LauncherEntry.withBuiltins(listOf(entry("firefox", "Firefox"), entry("tetris", "Tetris")), builtins)
        assertEquals(
            listOf("tawc:tasks", "tawc:term", "tetris"),
            LauncherEntry.filter(all, showHidden = false, query = "t").map { it.id },
        )
        assertEquals(
            listOf("tawc:term"),
            LauncherEntry.filter(all, showHidden = false, query = "term").map { it.id },
        )
    }

    @Test
    fun builtinsHideLikeAnyEntry() {
        val all = LauncherEntry.withBuiltins(listOf(entry("firefox", "Firefox")), builtins)
        assertEquals(
            listOf("firefox", "tawc:tasks"),
            LauncherEntry.filter(hide(all, setOf("tawc:term")), showHidden = false, query = "").map { it.id },
        )
    }

    @Test
    fun formerUpdateTileIsNotListed() {
        assertEquals(false, LauncherEntry.Builtin.UPDATE.listed)
        assertEquals(true, LauncherEntry.Builtin.TERM.listed)
        assertEquals(true, LauncherEntry.Builtin.TASKS.listed)
    }

    @Test
    fun someTilesOnlyWhereInstalledOnTawcroot() {
        val always = listOf(LauncherEntry.Builtin.TERM, LauncherEntry.Builtin.TASKS)
        assertEquals(always, LauncherEntry.offeredBuiltins(tawcroot = true, syncthingInstalled = false, adbInstalled = false))
        assertEquals(always + LauncherEntry.Builtin.SYNCTHING, LauncherEntry.offeredBuiltins(tawcroot = true, syncthingInstalled = true, adbInstalled = false))
        assertEquals(always + LauncherEntry.Builtin.DEBLOATER, LauncherEntry.offeredBuiltins(tawcroot = true, syncthingInstalled = false, adbInstalled = true))
        assertEquals(listOf(LauncherEntry.Builtin.TASKS), LauncherEntry.offeredBuiltins(tawcroot = false, syncthingInstalled = true, adbInstalled = true))
        assertEquals(true, LauncherEntry.Builtin.DEBLOATER.pinnable)
        assertEquals(false, LauncherEntry.Builtin.DEBLOATER.editable)
        assertEquals(true, LauncherEntry.Builtin.SYNCTHING.pinnable)
        assertEquals(false, LauncherEntry.Builtin.SYNCTHING.opensTerminal)
        assertEquals(false, LauncherEntry.Builtin.TASKS.pinnable)
    }

    @Test
    fun syncthingTileHidesThePackageLaunchers() {
        val scanned = listOf(entry("firefox", "Firefox"), entry("syncthing-start", "Start Syncthing"), entry("syncthing-ui", "Syncthing Web UI"))
        val withTile = builtins + builtin(LauncherEntry.Builtin.SYNCTHING, "Syncthing")
        assertEquals(listOf("firefox"), LauncherEntry.withoutSyncthingLaunchers(scanned, withTile).map { it.id })
        assertEquals(scanned, LauncherEntry.withoutSyncthingLaunchers(scanned, builtins))
        // A shortcut the user made with that id stays.
        val shortcut = entry("syncthing-ui", "Mine").copy(source = LauncherEntry.Source.SHORTCUT)
        assertEquals(listOf(shortcut), LauncherEntry.withoutSyncthingLaunchers(listOf(shortcut), withTile))
    }

    @Test
    fun builtinIdsRoundTrip() {
        for (b in LauncherEntry.Builtin.entries) assertEquals(b, LauncherEntry.Builtin.fromId(b.id))
        assertEquals(null, LauncherEntry.Builtin.fromId("firefox"))
    }
}
