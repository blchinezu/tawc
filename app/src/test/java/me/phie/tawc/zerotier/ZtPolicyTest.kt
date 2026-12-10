package me.phie.tawc.zerotier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZtPolicyTest {

    private fun net(id: String, addr: String, vararg routes: ZtRoute, mtu: Int = 2800) =
        ZtNetStatus(id, id, "OK", mtu, listOf(ZtPrefix.parse(addr)!!), routes.toList())

    private val privacy = net("p", "10.147.19.5/24", ZtRoute(ZtPrefix("0.0.0.0", 0), "10.147.19.1"))
    private val home = net("h", "10.147.17.5/24", ZtRoute(ZtPrefix("192.168.5.0", 24), "10.147.17.1"))
    private val lab = net("l", "10.147.20.5/24")

    private val networks = listOf(
        ZtNetwork("p", routeAll = true, distros = setOf("debian")),
        ZtNetwork("h", distros = setOf("debian", "arch")),
        ZtNetwork("l", distros = setOf("void")),
    )
    private val carried = mapOf("p" to privacy, "h" to home, "l" to lab)

    @Test
    fun routeAllDistro() {
        val text = ZtPolicy.build("debian", networks, carried, setOf("p"), 17)!!
        val lines = text.lines()
        assertEquals("tun 17 1", lines[0])
        assertTrue("route 10.147.19.5" in lines)
        assertTrue("hide" in lines)
        assertTrue("allow 10.147.19.0/24 10.147.19.5" in lines)
        assertTrue("allow 10.147.17.0/24 10.147.17.5" in lines)
        assertTrue("allow 192.168.5.0/24 10.147.17.5" in lines)
        assertTrue("show 10.147.19.5" in lines)
        assertTrue("show 10.147.17.5" in lines)
        assertTrue("deny 10.147.20.0/24" in lines)
        assertFalse(lines.any { it.startsWith("allow 0.0.0.0") })
    }

    @Test
    fun routeAllDistroWithoutItsNetworkRefusesEverything() {
        val text = ZtPolicy.build("debian", networks, mapOf("l" to lab), setOf("p"), 17)!!
        val lines = text.lines()
        assertEquals("tun 0 0", lines[0])
        assertTrue("route 0.0.0.0" in lines)
        assertFalse(lines.any { it.startsWith("allow") })
        // Same with no tunnel at all, and after the network disconnected
        // (no longer connected with route all): its settings still say so.
        assertEquals("tun 0 0", ZtPolicy.build("debian", networks, emptyMap(), setOf("p"), 0)!!.lines()[0])
        val after = ZtPolicy.build("debian", networks, emptyMap(), emptySet(), 0)!!.lines()
        assertEquals(listOf("tun 0 0", "route 0.0.0.0", "hide"), after.take(3))
        // Carried, but connected before route all was switched on: still nothing.
        val notYet = ZtPolicy.build("debian", networks, carried, emptySet(), 17)!!.lines()
        assertEquals("tun 0 0", notYet[0])
        assertFalse(notYet.any { it.startsWith("allow") })
    }

    @Test
    fun otherDistrosGoAroundAndStayOut() {
        val arch = ZtPolicy.build("arch", networks, carried, setOf("p"), 17)!!.lines()
        assertEquals("tun 17 1", arch[0])
        assertFalse(arch.any { it.startsWith("route") || it == "hide" })
        assertTrue("allow 10.147.17.0/24 10.147.17.5" in arch)
        assertTrue("deny 10.147.19.0/24" in arch)
        assertTrue("deny 10.147.20.0/24" in arch)
        val unlinked = ZtPolicy.build("alpine", networks, carried, setOf("p"), 17)!!.lines()
        assertEquals("tun 17 1", unlinked[0])
        assertFalse(unlinked.any { it.startsWith("allow") })
    }

    @Test
    fun nothingWithoutTunnelOrRouteAll() {
        assertNull(ZtPolicy.build("arch", networks, emptyMap(), emptySet(), 0))
        // A tunnel without route all: no default, ranges still policed.
        val lines = ZtPolicy.build("arch", networks, mapOf("h" to home, "l" to lab), emptySet(), 9)!!.lines()
        assertEquals("tun 9 0", lines[0])
        assertTrue("deny 10.147.20.0/24" in lines)
    }

    @Test
    fun routeAllTunnelSpec() {
        assertEquals("10.147.19.1", privacy.defaultVia)
        assertNull(home.defaultVia)
        val spec = ZtTunnelSpec.of(listOf(privacy, home), setOf("p"))
        assertEquals(listOf(ZtTunnelSpec.DEFAULT_ROUTE), spec.routes)
        assertEquals(listOf("p"), spec.routeAllIds)
        assertEquals(2, spec.addresses.size)
        val more = ZtTunnelSpec.of(listOf(privacy, home, net("x", "10.147.30.5/24", mtu = 1400)), setOf("p"))
        // The MTU follows the route-all networks only.
        assertEquals(2800, more.mtu)
        assertFalse(ZtTunnelSpec.of(listOf(home)).hasDefaultRoute)
    }

    @Test
    fun sharedNetworksAreEveryones() {
        val nets = listOf(
            ZtNetwork("h", share = true),
            ZtNetwork("p", routeAll = true, distros = setOf("debian")),
            ZtNetwork("l", distros = setOf("void")),
        )
        val c = mapOf("h" to home, "l" to lab)
        // An unlinked distro reaches the shared network like any app.
        val arch = ZtPolicy.build("arch", nets, c, emptySet(), 9, setOf("h"))!!.lines()
        assertEquals("tun 9 0", arch[0])
        assertFalse(arch.any { it.startsWith("deny 10.147.17.") || it.startsWith("deny 192.168.5.") })
        assertTrue("deny 10.147.20.0/24" in arch)
        // A shared route-all network: no going around it.
        val sharedAll = listOf(ZtNetwork("p", routeAll = true, share = true, distros = setOf("debian")))
        val other = ZtPolicy.build("arch", sharedAll, mapOf("p" to privacy), setOf("p"), 9, setOf("p"))!!.lines()
        assertEquals("tun 9 0", other[0])
        assertFalse(other.any { it.startsWith("deny") })
        // A route-all distro stays inside its own networks, shared or not.
        val debian = ZtPolicy.build("debian", nets, mapOf("h" to home, "p" to privacy), setOf("p"), 9, setOf("h"))!!.lines()
        assertTrue("deny 10.147.17.0/24" in debian)
    }

    @Test
    fun sharedTunnelSpec() {
        val shared = net("s", "10.147.17.5/24", ZtRoute(ZtPrefix("192.168.5.0", 24), "10.147.17.1")).copy(dnsServers = listOf("10.147.17.1"), dnsDomain = "home.arpa")
        val spec = ZtTunnelSpec.of(listOf(lab, shared), emptySet(), setOf("s"))
        assertTrue(spec.allApps)
        // Only the shared network is routed; the other is reached through tawcroot.
        assertEquals(listOf(ZtPrefix("10.147.17.0", 24), ZtPrefix("192.168.5.0", 24)), spec.routes)
        assertEquals("10.147.17.5", spec.addresses.first().ip)
        assertEquals(listOf("10.147.17.1"), spec.dnsServers)
        assertEquals(listOf("home.arpa"), spec.searchDomains)
        assertFalse(spec.bypassApp)
        val all = ZtTunnelSpec.of(listOf(lab, privacy), setOf("p"), setOf("p"))
        assertEquals(listOf(ZtTunnelSpec.DEFAULT_ROUTE), all.routes)
        assertFalse(all.bypassApp)
        assertTrue(ZtTunnelSpec.of(listOf(lab, privacy), setOf("p")).bypassApp)
    }

    @Test
    fun incompatibleCombinations() {
        // shared + route-all not shared
        assertTrue(ZtNetwork.incompatible(true, false, false, true))
        assertTrue(ZtNetwork.incompatible(false, true, true, false))
        // two shared route-all
        assertTrue(ZtNetwork.incompatible(true, true, true, true))
        // fine together
        assertFalse(ZtNetwork.incompatible(true, false, false, false))
        assertFalse(ZtNetwork.incompatible(true, true, true, false))
        assertFalse(ZtNetwork.incompatible(false, true, false, true))
        assertFalse(ZtNetwork.incompatible(true, true, false, false))
    }
}
