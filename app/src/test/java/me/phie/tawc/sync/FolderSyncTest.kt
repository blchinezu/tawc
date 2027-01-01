package me.phie.tawc.sync

import me.phie.tawc.folders.RemoteFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderSyncTest {
    private var clock = 1_000L

    private inner class Device(val name: String, val tiles: Map<String, String>) {
        var list = emptyList<RemoteFolder>()
        var editedAt = 0L
        var items = emptyMap<String, SyncItem>()
        var applied = emptyMap<String, Applied>()
        var joined = false
        var busy = false

        fun edit(change: (List<RemoteFolder>) -> List<RemoteFolder>) {
            list = change(list)
            editedAt = ++clock
        }

        fun sync(vararg others: Device): FolderSync.Result {
            clock++
            val remote = DeviceFile.merge(others.map { DeviceFile(it.name, it.name, "x", it.items) })
            val r = FolderSync(name, clock, editedAt, !joined, tiles).merge(list, items, applied, remote)
            joined = true
            items = r.items
            applied = r.applied
            if (r.wanted != null && !busy) list = r.wanted!!
            if (r.wanted == null || !busy) applied = r.then
            return r
        }
    }

    private val a = Device("a", mapOf("box" to "tile:1", "nas" to "tile:2"))
    private val b = Device("b", mapOf("box-2" to "tile:1", "nas" to "tile:2"))
    private val media = RemoteFolder("m", "box", "/srv/media", "/root/Media")

    private fun both() {
        a.sync(b)
        b.sync(a)
        a.sync(b)
    }

    @Test fun goesToTheOtherWithItsTile() {
        a.edit { it + media }
        both()
        assertEquals(listOf(media.copy(tile = "box-2")), b.list)
        assertNull(b.sync(a).wanted)
        assertEquals(a.items, b.items)
    }

    @Test fun changesAndRemovals() {
        a.edit { it + media }
        both()
        b.edit { l -> l.map { it.copy(path = "/srv/films", always = true) } }
        b.sync(a)
        a.sync(b)
        assertEquals(listOf(media.copy(path = "/srv/films", always = true)), a.list)
        a.edit { emptyList() }
        both()
        assertEquals(emptyList<RemoteFolder>(), b.list)
    }

    @Test fun waitsWhileSomethingRuns() {
        a.edit { it + media }
        b.busy = true
        both()
        assertEquals(emptyList<RemoteFolder>(), b.list)
        // Nothing of that looks like something b did.
        b.sync(a)
        a.sync(b)
        assertEquals(listOf(media), a.list)
        b.busy = false
        b.sync(a)
        assertEquals(1, b.list.size)
        a.sync(b)
        assertEquals(listOf(media), a.list)
    }

    @Test fun cutOffAfterTheChange() {
        a.edit { it + media }
        a.sync(b)
        val r = b.sync(a)
        // Written, but what was done wasn't.
        b.applied = r.applied
        b.sync(a)
        a.sync(b)
        assertEquals("a", b.items.values.single().by)
        assertEquals(listOf(media), a.list)
    }

    @Test fun samePlaceOnBothBeforeJoining() {
        a.edit { it + media }
        a.sync()
        b.edit { it + media.copy(id = "other", tile = "box-2") }
        b.sync(a)
        a.sync(b)
        b.sync(a)
        assertEquals(listOf("m"), a.list.map { it.id })
        assertEquals(listOf("m"), b.list.map { it.id })
    }

    @Test fun samePlaceMadeOnBothLater() {
        both()
        a.edit { it + media }
        b.edit { it + media.copy(id = "other", tile = "nas") }
        both()
        both()
        assertEquals(listOf("other"), a.list.map { it.id })
        assertEquals(listOf("other"), b.list.map { it.id })
    }

    @Test fun joiningKeepsBoth() {
        a.edit { it + media }
        a.sync()
        b.edit { it + RemoteFolder("w", "nas", "", "/root/Work") }
        val r = b.sync(a)
        assertEquals(listOf("Media"), r.added)
        assertEquals(listOf("Work"), r.sent)
        a.sync(b)
        assertEquals(setOf("m", "w"), a.list.map { it.id }.toSet())
        assertEquals(setOf("m", "w"), b.list.map { it.id }.toSet())
    }

    @Test fun noMoreThanFit() {
        a.edit { l -> l + (1..8).map { RemoteFolder("a$it", "box", "", "/root/a$it") } }
        b.edit { l -> l + RemoteFolder("b1", "nas", "", "/root/b1") }
        both()
        both()
        assertEquals(8, a.list.size)
        assertEquals(8, b.list.size)
        assertEquals(9, a.items.values.count { !it.deleted })
    }

    @Test fun tileThatComesLater() {
        val c = Device("c", emptyMap())
        a.edit { it + media }
        a.sync()
        c.sync(a)
        assertEquals("tile:1", c.list.single().tile)
        val later = Device("c", mapOf("box" to "tile:1")).also {
            it.list = c.list
            it.items = c.items
            it.applied = c.applied
            it.joined = true
        }
        later.sync(a)
        assertEquals("box", later.list.single().tile)
        later.sync(a)
        assertEquals("a", later.items.values.single().by)
    }
}
