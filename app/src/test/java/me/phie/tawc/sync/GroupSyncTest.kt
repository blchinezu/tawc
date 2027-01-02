package me.phie.tawc.sync

import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.TileGroup
import me.phie.tawc.launcher.WebApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Groups and the tiles in them, as [SyncPass] puts the two together. */
class GroupSyncTest {
    private var clock = 1_000L

    private inner class Device(val name: String, var store: LauncherEntries = LauncherEntries()) {
        var editedAt = 0L
        var items = emptyMap<String, SyncItem>()
        var applied = emptyMap<String, Applied>()
        var joined = false
        lateinit var last: GroupSync.Result

        fun edit(f: (LauncherEntries) -> LauncherEntries) {
            store = f(store)
            editedAt = ++clock
        }

        fun sync(vararg others: Device) {
            clock++
            val remote = DeviceFile.merge(others.map { DeviceFile(it.name, it.name, "x", it.items) })
            val g = GroupSync(name, clock, editedAt, !joined).merge(store, items, applied, remote)
            val t = TileSync(name, clock, editedAt, !joined, { null }, { _, _ -> null }).merge(g.store, items, applied, remote)
            last = g
            joined = true
            items = remote.filterKeys { !TileSync.handles(it) && !GroupSync.handles(it) } + g.items + t.items
            applied = g.applied + t.applied
            val next = t.store.regrouped(g.moved)
            if (next != store) {
                store = next
                editedAt = clock
            }
        }

        fun groups() = store.allGroups.map { it.name ?: it.id }
        /** Tile to the name of its group. */
        fun tiles() = (store.overrides + store.shortcuts).mapNotNull { (id, f) -> store.allGroups.firstOrNull { it.own && it.id == f.group }?.let { id to it.name!! } }.toMap()
    }

    private val a = Device("a")
    private val b = Device("b")
    private val usual = listOf("websites", "programs", "terminals")

    private fun both() = repeat(3) {
        a.sync(b)
        b.sync(a)
    }

    private fun site(name: String) = EntryFields(name = name, web = WebApp("https://$name.example"))

    private fun same() {
        assertEquals(a.store.allGroups, b.store.allGroups)
        assertEquals(a.tiles(), b.tiles())
        assertEquals(a.items, b.items)
    }

    @Test fun groupsTheirOrderAndTheirTilesReachTheOtherDevice() {
        both()
        a.edit { it.withShortcut("tawc:app:nas", site("nas")).withGroup("h", "Home").inGroup(listOf("tawc:app:nas", "zen"), "h").withGroup("programs", "Apps") }
        both()
        assertEquals(listOf("Home", "websites", "Apps", "terminals"), b.groups())
        assertEquals(mapOf("zen" to "Home", "tawc:app:nas" to "Home"), b.tiles())
        b.edit { it.withGroupOrder(listOf("websites", "h", "terminals", "programs")).withGroup("h", "House").withGroup("programs", null) }
        both()
        assertEquals(listOf("websites", "House", "terminals", "programs"), a.groups())
        b.edit { it.withoutGroup("h") }
        both()
        assertEquals(listOf("websites", "terminals", "programs"), a.groups())
        assertEquals(EntryFields(name = "nas", web = WebApp("https://nas.example")), a.store.shortcuts["tawc:app:nas"])
        assertTrue(a.store.overrides.isEmpty())
        same()
    }

    @Test fun nobodyWhoTouchedNothingTellsAnything() {
        both()
        assertTrue(a.items.isEmpty() && b.items.isEmpty())
        assertEquals(LauncherEntries(), a.store)
    }

    @Test fun nothingIsSentTwice() {
        a.edit { it.withGroup("h", "Home").inGroup(listOf("zen"), "h") }
        both()
        val before = a.items
        both()
        assertEquals(before, a.items)
        assertEquals(before, b.items)
        assertTrue(before.values.all { it.by == "a" })
    }

    @Test fun groupsMadeOnBothApart() {
        both()
        a.edit { it.withGroup("h", "Home").inGroup(listOf("zen"), "h") }
        b.edit { it.withGroup("g", "Games").inGroup(listOf("doom"), "g") }
        both()
        assertEquals(setOf("Home", "Games"), a.groups().take(2).toSet())
        assertEquals(usual, a.groups().drop(2))
        assertEquals(mapOf("zen" to "Home", "doom" to "Games"), b.tiles())
        same()
        // The order is still one that can be changed.
        b.edit { it.withGroupOrder(listOf("programs", "h", "g")) }
        both()
        assertEquals(listOf("programs", "Home", "Games", "websites", "terminals"), a.groups())
        same()
    }

    @Test fun oneOfTheSameNameOnBothIsOneAfterJoining() {
        a.edit { it.withShortcut("tawc:app:nas", site("nas")).withGroup("h1", "Home").inGroup(listOf("tawc:app:nas", "zen"), "h1") }
        a.sync()
        b.edit { it.withShortcut("tawc:app:mail", site("mail")).withGroup("g", "Games").withGroup("h2", "home").inGroup(listOf("tawc:app:mail", "zen"), "h2").inGroup(listOf("doom"), "g") }
        b.sync(a)
        assertEquals(listOf("Games"), b.last.sent)
        both()
        assertEquals(listOf("Games", "Home") + usual, a.groups())
        assertEquals(mapOf("tawc:app:nas" to "Home", "zen" to "Home", "tawc:app:mail" to "Home", "doom" to "Games"), a.tiles())
        same()
    }

    @Test fun oneOfTheSameNameMadeOnBothLater() {
        for ((mine, theirs) in listOf("h1" to "h2", "h4" to "h3")) {
            val a = Device("a")
            val b = Device("b")
            fun both() = repeat(3) {
                a.sync(b)
                b.sync(a)
            }
            both()
            a.edit { it.withGroup(mine, "Home").inGroup(listOf("zen"), mine) }
            b.edit { it.withGroup(theirs, "Home").inGroup(listOf("doom"), theirs) }
            both()
            for (d in listOf(a, b)) {
                assertEquals(listOf("Home") + usual, d.groups())
                assertEquals(mapOf("zen" to "Home", "doom" to "Home"), d.tiles())
            }
            assertEquals(a.items, b.items)
        }
    }

    @Test fun joiningBringsNothingBackAndLosesNothing() {
        a.edit { it.withGroup("h", "Home").inGroup(listOf("zen"), "h") }
        both()
        // b's sync is turned off and on again, with a group deleted meanwhile.
        b.joined = false
        b.items = emptyMap()
        b.applied = emptyMap()
        a.edit { it.withoutGroup("h") }
        a.sync()
        b.sync(a)
        assertEquals(listOf("Home") + usual, b.groups())
        both()
        assertEquals(listOf("Home") + usual, a.groups())
        same()
    }

    @Test fun theOthersOrderAndNamesCountWhenJoining() {
        a.edit { it.withGroup("websites", "Sites").withGroupOrder(listOf("terminals", "websites", "programs")) }
        a.sync()
        b.edit { it.withGroup("websites", "Web").withGroup("programs", "Apps").withGroupOrder(listOf("programs", "terminals", "websites")) }
        both0()
        assertEquals(listOf("terminals", "Sites", "Apps"), a.groups())
        same()
    }

    private fun both0() {
        b.sync(a)
        both()
    }

    @Test fun cutOffAfterTheChange() {
        a.edit { it.withGroup("h", "Home") }
        a.sync(b)
        b.sync(a)
        // Written, but that it was isn't known.
        b.applied = emptyMap()
        b.sync(a)
        both()
        assertTrue(b.items.values.all { it.by == "a" })
        same()
    }

    @Test fun aNameOfANewerTawcIsPassedOn() {
        val odd = mapOf("group:x" to SyncItem(5, "c", """{"label":"?"}"""))
        val r = GroupSync("a", 10, 9, false).merge(LauncherEntries(), emptyMap(), emptyMap(), odd)
        assertEquals(odd, r.items)
        assertNull(r.applied["group:x"])
        assertEquals(LauncherEntries(), r.store)
    }

    /** Whatever two people do apart, both devices show the same in the end, and every tile is still there. */
    @Test fun devicesAgreeInTheEnd() {
        for (seed in 0 until 300) {
            val r = Random(seed)
            val a = Device("a")
            val b = Device("b")
            val names = listOf("Home", "Work", "Games")
            var n = 0
            repeat(25) {
                val d = if (r.nextBoolean()) a else b
                val own = d.store.allGroups.filter { it.own }
                when (r.nextInt(7)) {
                    0 -> names.filter { n -> own.none { it.name == n } }.randomOrNull(r)?.let { name -> d.edit { it.withGroup("g${r.nextInt(100)}x${n++}", name) } }
                    1 -> own.randomOrNull(r)?.let { g -> d.edit { it.withoutGroup(g.id) } }
                    2 -> d.edit { s -> s.withGroupOrder(s.allGroups.map { it.id }.shuffled(r)) }
                    3 -> own.randomOrNull(r)?.let { g -> names.filter { n -> own.none { it.name == n } }.randomOrNull(r)?.let { name -> d.edit { it.withGroup(g.id, name) } } }
                    4 -> d.edit { it.inGroup(listOf("t${r.nextInt(6)}"), own.randomOrNull(r)?.id) }
                    5 -> d.edit { it.withGroup("websites", if (r.nextBoolean()) "Sites" else null) }
                    else -> if (d === a) a.sync(b) else b.sync(a)
                }
            }
            repeat(5) {
                a.sync(b)
                b.sync(a)
            }
            assertEquals("$seed", a.store.allGroups, b.store.allGroups)
            assertEquals("$seed", a.tiles(), b.tiles())
            assertEquals("$seed", a.items, b.items)
            val live = a.store.allGroups.filter { it.own }.map { TileGroup.nameKey(it.name!!) }
            assertEquals("$seed", live.distinct(), live)
            val before = a.items
            a.sync(b)
            assertEquals("$seed settles", before, a.items)
        }
    }
}
