package me.phie.tawc.zerotier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ZtModelTest {

    @Test
    fun normalizesNetworkIds() {
        assertEquals("8056c2e21c000001", ZtNetwork.normalizeId(" 8056 C2E2 1C00 0001 "))
        assertNull(ZtNetwork.normalizeId("8056c2e21c00000"))
        assertNull(ZtNetwork.normalizeId("8056c2e21c00000g"))
    }

    @Test
    fun networkListRoundTrips() {
        val nets = listOf(
            ZtNetwork("8056c2e21c000001", name = "home", distros = setOf("debian", "arch")),
            ZtNetwork("8056c2e21c000002", routeAll = true, share = true, autoDisconnect = false, blockAndo = false),
        )
        assertEquals(nets, ZtNetwork.parseList(ZtNetwork.listToJson(nets)))
    }

    @Test
    fun networkDefaultsAndJunk() {
        val parsed = ZtNetwork.parseList("""{"networks":[{"id":"8056C2E21C000001"},{"id":"bad"},{"id":"8056c2e21c000001"}]}""")
        assertEquals(listOf(ZtNetwork("8056c2e21c000001")), parsed)
        val n = parsed.single()
        assertTrue(n.autoDisconnect)
        assertTrue(n.blockAndo)
        assertFalse(n.routeAll)
        assertEquals(emptyList<ZtNetwork>(), ZtNetwork.parseList("not json"))
        assertEquals("8056c2e21c000001", n.label)
    }

    @Test
    fun prefixMath() {
        val p = ZtPrefix.parse("10.147.17.5/24")!!
        assertEquals("10.147.17.0", p.network)
        assertTrue(p.overlaps(ZtPrefix.parse("10.147.0.0/16")!!))
        assertFalse(p.overlaps(ZtPrefix.parse("10.147.18.0/24")!!))
        assertFalse(ZtPrefix.parse("fd00::1/88")!!.isIpv4)
        assertNull(ZtPrefix.parse("10.0.0.1"))
    }

    private val status = """
        {"running":true,"address":"89e92ceee5","online":true,"port":23456,"tunnel":false,"error":"",
         "networks":[
          {"id":"8056c2e21c000001","name":"home","status":"OK","mac":"32:aa:bb:cc:dd:01","mtu":2800,
           "addresses":["10.147.17.5/24","fd80:56c2:e21c::1/88"],
           "routes":[{"target":"10.147.17.0/24","via":""},{"target":"192.168.1.0/24","via":"10.147.17.1"},{"target":"0.0.0.0/0","via":"10.147.17.1"}],
           "dns_domain":"","dns_servers":[]},
          {"id":"8056c2e21c000002","name":"lab","status":"ACCESS_DENIED","mac":"","mtu":0,"addresses":[],"routes":[],"dns_domain":"","dns_servers":[]}
         ]}
    """.trimIndent()

    @Test
    fun parsesNodeStatus() {
        val s = ZtNodeStatus.parse(status)
        assertTrue(s.running && s.online)
        assertEquals("89e92ceee5", s.address)
        val home = s.networks["8056c2e21c000001"]!!
        assertTrue(home.usable)
        assertEquals(listOf(ZtPrefix("10.147.17.5", 24)), home.ipv4Addresses)
        assertFalse(s.networks["8056c2e21c000002"]!!.usable)
        assertFalse(ZtNodeStatus.parse("{}").running)
    }

    @Test
    fun tunnelSpecLeavesOutDefaultRoutes() {
        val home = ZtNodeStatus.parse(status).networks["8056c2e21c000001"]!!
        val spec = ZtTunnelSpec.of(listOf(home))
        assertEquals(listOf("8056c2e21c000001"), spec.networkIds)
        assertEquals(listOf(ZtPrefix("10.147.17.5", 24)), spec.addresses)
        assertEquals(listOf(ZtPrefix("10.147.17.0", 24), ZtPrefix("192.168.1.0", 24)), spec.routes)
        assertEquals(2800, spec.mtu)
    }

    @Test
    fun findsOverlaps() {
        val a = ZtNetStatus("a", "a", "OK", 2800, listOf(ZtPrefix("10.147.17.5", 24)), emptyList())
        val b = ZtNetStatus("b", "b", "OK", 2800, listOf(ZtPrefix("10.147.17.9", 24)), emptyList())
        val c = ZtNetStatus("c", "c", "OK", 1500, listOf(ZtPrefix("10.147.18.9", 24)), emptyList())
        assertEquals(b to a, ZtTunnelSpec.firstOverlap(listOf(a, b)))
        assertNull(ZtTunnelSpec.firstOverlap(listOf(a, c)))
        assertEquals(1500, ZtTunnelSpec.of(listOf(a, c)).mtu)
    }

    @Test
    fun rootfsToDistro() {
        assertEquals("debian", ZtGate.distroOfRootfs("/data/data/me.phie.tawc/distros/debian/rootfs"))
        assertEquals("debian", ZtGate.distroOfRootfs("/data/data/me.phie.tawc/distros/debian/rootfs/"))
        assertNull(ZtGate.distroOfRootfs("/somewhere/else"))
    }

    @Test
    fun historyKeepsThirtyDaysNewestFirst() {
        val dir = Files.createTempDirectory("zthistory").toFile()
        try {
            var now = 1_000_000_000_000L
            val h = ZtHistory(File(dir, "h.jsonl")) { now }
            h.add("old")
            now += ZtHistory.KEEP_MS + 1
            h.add("new")
            assertEquals(listOf("new"), h.entries().map { it.text })
            assertTrue(h.entries().single().formatted().matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}  new""")))
        } finally {
            dir.deleteRecursively()
        }
    }
}
