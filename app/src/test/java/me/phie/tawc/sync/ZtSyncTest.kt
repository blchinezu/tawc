package me.phie.tawc.sync

import me.phie.tawc.zerotier.ZtNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZtSyncTest {
    private var clock = 1_000L
    private val a = "a".repeat(16)
    private val b = "b".repeat(16)
    private val c = "c".repeat(16)

    /** A device with one distro, `d`, in the folder. */
    private inner class Device(val name: String, val folder: HashMap<String, SyncItem>, var nets: List<ZtNetwork> = emptyList()) {
        var item: SyncItem? = null
        var applied: Applied? = null
        var joined = false
        var plan: ZtSync.Plan? = null

        fun linked() = nets.filter { "d" in it.distros }

        fun sync(apply: Boolean = true): ZtSync.Result {
            clock += 10
            val remote = folder.values.reduceOrNull { x, y -> if (x.newerThan(y)) x else y }
            val r = ZtSync.merge(linked(), item, applied, remote, name, clock, !joined)
            joined = true
            item = r.item
            applied = r.applied
            val wanted = r.wanted
            if (wanted != null && apply) {
                plan = ZtSync.plan(nets, "d", wanted).also { nets = it.next }
                applied = ZtSync.appliedNow(linked(), item!!)
            }
            r.item?.let { folder[name] = it }
            return r
        }
    }

    private fun net(id: String, vararg distros: String = arrayOf("d")) = ZtNetwork(id, distros = distros.toSet())

    private fun config(d: Device) = d.linked().map { it.copy(distros = emptySet(), waiting = false, name = "") }.sortedBy { it.id }

    @Test
    fun aReplacedNetworkIsReplacedInOneStep() {
        val f = HashMap<String, SyncItem>()
        val one = Device("one", f, listOf(net(a).copy(routeAll = true, offOnWifi = listOf("Home"))))
        val two = Device("two", f)
        one.sync()
        two.sync()
        assertEquals(config(one), config(two))
        assertTrue(two.nets.single().waiting)
        assertEquals(listOf(a), two.plan!!.added.map { it.id })

        one.nets = listOf(net(b).copy(routeAll = true, blockAndo = false))
        one.sync()
        two.sync()
        assertEquals(config(one), config(two))
        val p = two.plan!!
        assertEquals(listOf(a), p.removed.map { it.id })
        assertEquals(listOf(b), p.added.map { it.id })
        assertFalse(p.endsRouteAll)
        assertFalse(two.sync().sent)
        assertFalse(one.sync().sent)
    }

    @Test
    fun aNetworkAnotherDistroUsesIsOnlyUnlinked() {
        val p = ZtSync.plan(listOf(net(a, "d", "x").copy(routeAll = true), net(b, "x"), net(c)), "d", emptyList())
        assertEquals(listOf(net(a, "x").copy(routeAll = true), net(b, "x")), p.next)
        assertEquals(listOf(c), p.removed.map { it.id })
        assertTrue(p.endsRouteAll)
        assertEquals(setOf("d", "x"), p.distros)
    }

    @Test
    fun aNetworkThatIsHereAlreadyIsLinkedAndSet() {
        val here = net(a, "x").copy(name = "home")
        val p = ZtSync.plan(listOf(here, net(b, "x")), "d", listOf(ZtNetwork(a, name = "old", autoDisconnect = false)))
        assertEquals(here.copy(distros = setOf("x", "d"), autoDisconnect = false), p.next[0])
        assertEquals(net(b, "x"), p.next[1])
        assertEquals(setOf("d", "x"), p.distros)
        assertEquals(emptyList<ZtNetwork>(), p.added + p.removed)
    }

    @Test
    fun theFirstSyncKeepsBothSidesNetworks() {
        val f = HashMap<String, SyncItem>()
        val one = Device("one", f, listOf(net(a).copy(routeAll = true)))
        val two = Device("two", f, listOf(net(a).copy(share = true), net(b), net(c).copy(routeAll = true)))
        one.sync()
        two.sync()
        one.sync()
        // One network at most routes everything: the one that is synced already.
        assertEquals(listOf(net(a).copy(routeAll = true, distros = emptySet()), net(b).copy(distros = emptySet())), config(two))
        assertEquals(config(one), config(two))
        assertFalse(two.sync().sent)
    }

    @Test
    fun nothingToSayWithoutNetworks() {
        val f = HashMap<String, SyncItem>()
        val one = Device("one", f)
        assertNull(one.sync().item)
        assertTrue(f.isEmpty())
        // The last network removed is a change; so is a first one.
        one.nets = listOf(net(a))
        assertTrue(one.sync().sent)
        one.nets = emptyList()
        assertTrue(one.sync().sent)
        val two = Device("two", f, listOf(net(b)))
        two.sync()
        one.sync()
        assertEquals(listOf(b), one.linked().map { it.id })
    }

    @Test
    fun aChangeThatHasToWaitIsStillThereNextTime() {
        val f = HashMap<String, SyncItem>()
        val one = Device("one", f, listOf(net(a)))
        val two = Device("two", f)
        two.sync()
        one.sync()
        repeat(3) { assertEquals(listOf(a), two.sync(apply = false).wanted?.map { it.id }) }
        two.sync()
        assertEquals(listOf(a), two.linked().map { it.id })
        assertNull(two.sync().wanted)
    }

    @Test
    fun aNameIsNoChange() {
        val f = HashMap<String, SyncItem>()
        val one = Device("one", f, listOf(net(a)))
        val two = Device("two", f)
        one.sync()
        two.sync()
        one.nets = one.nets.map { it.copy(name = "home") }
        assertFalse(one.sync().sent)
        one.nets = one.nets.map { it.copy(share = true) }
        one.sync()
        two.sync()
        assertEquals("home", two.nets.single().name)
    }
}
