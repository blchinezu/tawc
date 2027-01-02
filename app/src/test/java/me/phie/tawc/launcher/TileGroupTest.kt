package me.phie.tawc.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TileGroupTest {
    private val usual = listOf("websites", "programs", "terminals")

    private fun entry(id: String, terminal: Boolean = false, web: Boolean = false, group: String? = null) = LauncherEntry(
        id = id, name = id, comment = "", exec = id, terminal = terminal, iconPath = "", web = if (web) WebApp("https://$id.example") else null, group = group,
    )

    private fun LauncherEntries.order() = allGroups.map { it.id }

    @Test fun withoutAnyOfOnesOwnItIsAsItAlwaysWas() {
        assertEquals(usual, LauncherEntries().order())
        val shown = TileGroup.split(listOf(entry("htop", terminal = true), entry("gimp"), entry("mail", web = true), entry("vim", terminal = true)), LauncherEntries().allGroups)
        assertEquals(listOf("websites" to listOf("mail"), "programs" to listOf("gimp"), "terminals" to listOf("htop", "vim")), shown.map { (g, of) -> g.id to of.map { it.id } })
        // One without tiles doesn't show.
        assertEquals(listOf("programs"), TileGroup.split(listOf(entry("gimp")), LauncherEntries().allGroups).map { it.first.id })
    }

    @Test fun aTileIsInOneGroupOnly() {
        val s = LauncherEntries().withGroup("h", "Home")
        val shown = TileGroup.split(listOf(entry("nas", web = true, group = "h"), entry("mail", web = true), entry("box", terminal = true, group = "h")), s.allGroups)
        assertEquals(listOf("h" to listOf("nas", "box"), "websites" to listOf("mail")), shown.map { (g, of) -> g.id to of.map { it.id } })
    }

    @Test fun anEmptyOneOfOnesOwnStays() {
        assertEquals(listOf("h"), TileGroup.split(emptyList(), LauncherEntries().withGroup("h", "Home").allGroups).map { it.first.id })
    }

    @Test fun whatIsInAGroupThatIsGoneIsWithItsKind() {
        val e = entry("nas", web = true, group = "gone")
        assertEquals("websites", TileGroup.of(e, LauncherEntries().allGroups))
        // An automatic group isn't one to be put into.
        assertEquals("websites", TileGroup.of(e.copy(group = "programs"), LauncherEntries().allGroups))
    }

    @Test fun aNewOneIsFirstAndTheyCanBeMoved() {
        val s = LauncherEntries().withGroup("h", "Home").withGroup("w", "Work")
        assertEquals(listOf("w", "h") + usual, s.order())
        val moved = s.withGroupOrder(listOf("programs", "h", "websites", "w", "terminals"))
        assertEquals(listOf("programs", "h", "websites", "w", "terminals"), moved.order())
        assertEquals(moved.order(), moved.withGroup("h", "House").order())
        assertEquals("House", moved.withGroup("h", "House").allGroups[1].name)
        // One that came meanwhile isn't lost by an order that doesn't know it.
        assertEquals(listOf("w", "programs", "h", "websites", "terminals"), s.withGroupOrder(listOf("programs", "h", "websites", "terminals")).order())
    }

    @Test fun automaticOnesCanBeRenamedButStay() {
        val s = LauncherEntries().withGroup("websites", "Sites")
        assertEquals(usual, s.order())
        assertEquals("Sites", s.allGroups[0].name)
        assertNull(s.withGroup("websites", null).allGroups[0].name)
        assertEquals(s.allGroups, s.withoutGroup("websites").allGroups)
    }

    @Test fun deletingOnePutsItsTilesBack() {
        val s = LauncherEntries().withShortcut("tawc:app:nas", EntryFields(name = "NAS")).withOverride("gimp", EntryFields(name = "Paint"))
            .withGroup("h", "Home").withGroup("w", "Work").inGroup(listOf("tawc:app:nas", "gimp", "zen"), "h").inGroup(listOf("vlc"), "w")
        assertEquals("h", s.fields("zen")?.group)
        val gone = s.withoutGroup("h")
        assertEquals(listOf("w") + usual, gone.order())
        assertEquals(EntryFields(name = "NAS"), gone.shortcuts["tawc:app:nas"])
        assertEquals(EntryFields(name = "Paint"), gone.overrides["gimp"])
        // Nothing is left of what was only about the group.
        assertFalse("zen" in gone.overrides)
        assertEquals("w", gone.fields("vlc")?.group)
    }

    @Test fun aTileThatIsGoneIsntMadeAgain() {
        val s = LauncherEntries().withGroup("h", "Home").inGroup(listOf("tawc:app:gone"), "h")
        assertTrue(s.overrides.isEmpty() && s.shortcuts.isEmpty())
    }

    @Test fun builtInTilesCanBeInOne() {
        for (b in LauncherEntry.Builtin.entries) assertEquals("h", LauncherEntries().withGroup("h", "Home").inGroup(listOf(b.id), "h").fields(b.id)?.group)
    }

    @Test fun isStored() {
        val s = LauncherEntries().withShortcut("tawc:app:nas", EntryFields(name = "NAS")).withGroup("h", "Home").withGroup("websites", "Sites")
            .withGroupOrder(listOf("terminals", "h")).inGroup(listOf("tawc:app:nas"), "h")
        assertEquals(s, LauncherEntries.parse(s.toJson()))
        assertFalse("groups" in LauncherEntries().toJson())
        // What can't be a group isn't one.
        val odd = """{"groups": [1, {"id": "x"}, {"name": "y"}, {"id": ""}, {"id": "programs"}, {"id": "h", "name": "  Home "}]}"""
        assertEquals(listOf(TileGroup("programs"), TileGroup("h", "Home")), LauncherEntries.parse(odd).groups)
        assertEquals(emptyList<TileGroup>(), LauncherEntries.parse("""{"groups": {"a": 1}}""").groups)
    }

    @Test fun asItCameKeepsThePlace() {
        assertEquals(EntryFields(group = "h", hidden = true), EntryFields(name = "x", group = "h", hidden = true).reset())
    }

    @Test fun names() {
        assertNull(TileGroup.cleanName("  "))
        assertEquals("Home", TileGroup.cleanName(" Home "))
        assertEquals(TileGroup.NAME_LENGTH, TileGroup.cleanName("x".repeat(90))!!.length)
        assertTrue(TileGroup.sameName("home ", "Home"))
        assertFalse(TileGroup.sameName(null, null))
    }
}
