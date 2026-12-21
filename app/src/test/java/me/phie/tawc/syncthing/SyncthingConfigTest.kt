package me.phie.tawc.syncthing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Against the config Syncthing 2.2.0 wrote for `generate --gui-user=tawc --gui-password=-`. */
class SyncthingConfigTest {
    private val generated = javaClass.getResource("/syncthing/config.xml")!!.readText()

    @Test
    fun readsTheGuiNotTheDeviceAddress() {
        val gui = SyncthingConfig.readGui(generated)!!
        assertEquals("127.0.0.1", gui.host)
        assertEquals(8384, gui.port)
        assertEquals("cMVUXkgJjpdEcGpXqArsZkeikpoxuhFG", gui.apiKey)
        assertTrue(gui.auth)
        assertFalse(gui.tls)
        assertEquals("http://127.0.0.1:8384/", gui.baseUrl)
        assertEquals("127.0.0.1:8384", gui.hostHeader)
    }

    @Test
    fun noUserMeansNoAuth() {
        val xml = generated.replace("<user>tawc</user>", "<user></user>")
        assertFalse(SyncthingConfig.readGui(xml)!!.auth)
    }

    @Test
    fun badApiKeyIsDropped() {
        val xml = generated.replace("cMVUXkgJjpdEcGpXqArsZkeikpoxuhFG", "a b\r\nX-Evil: 1")
        assertNull(SyncthingConfig.readGui(xml)!!.apiKey)
    }

    @Test
    fun onlyLoopbackAddressesAreReachable() {
        assertEquals("127.0.0.1" to 8384, SyncthingConfig.loopbackAddress("127.0.0.1:8384"))
        assertEquals("127.0.0.1" to 8385, SyncthingConfig.loopbackAddress("localhost:8385"))
        assertEquals("127.0.0.1" to 8384, SyncthingConfig.loopbackAddress("0.0.0.0:8384"))
        assertEquals("127.0.0.1" to 8384, SyncthingConfig.loopbackAddress(":8384"))
        assertEquals("::1" to 8384, SyncthingConfig.loopbackAddress("[::1]:8384"))
        assertEquals("127.0.0.1" to 8443, SyncthingConfig.loopbackAddress("http://127.0.0.1:8443"))
        assertNull(SyncthingConfig.loopbackAddress("192.168.1.5:8384"))
        assertNull(SyncthingConfig.loopbackAddress("/run/syncthing.sock"))
        assertNull(SyncthingConfig.loopbackAddress("127.0.0.1:99999"))
        assertEquals("http://[::1]:8384/", SyncthingConfig.Gui("::1", 8384, null, false, false).baseUrl)
    }

    @Test
    fun editsKeepTheRestOfTheFile() {
        var xml = SyncthingConfig.withGuiAddress(generated, "127.0.0.1:8385")
        xml = SyncthingConfig.withSyncPort(xml, 22001)
        xml = SyncthingConfig.withStartBrowser(xml, false)
        xml = SyncthingConfig.withSessionSeconds(xml, 600)
        assertEquals(8385, SyncthingConfig.readGui(xml)!!.port)
        // The device's own address is not the GUI's.
        assertTrue(xml.contains("        <address>dynamic</address>"))
        assertTrue(xml.contains("        <listenAddress>tcp://0.0.0.0:22001</listenAddress>\n"))
        assertTrue(xml.contains("        <listenAddress>quic://0.0.0.0:22001</listenAddress>\n"))
        assertTrue(xml.contains("        <listenAddress>dynamic+https://relays.syncthing.net/endpoint</listenAddress>\n"))
        assertFalse(xml.contains("<listenAddress>default</listenAddress>"))
        assertTrue(xml.contains("<startBrowser>false</startBrowser>"))
        assertEquals(600L, SyncthingConfig.sessionSeconds(xml))
        assertEquals(setOf(8385, 22001), SyncthingConfig.usedPorts(xml))
        // Every other line is untouched: 4 lines out, 6 in (the listen address became three).
        val before = generated.lines()
        val after = xml.lines()
        assertEquals(4, before.count { it !in after })
        assertEquals(6, after.count { it !in before })
        assertEquals(before.size + 2, after.size)
        assertTrue(xml.endsWith("</configuration>\n") || xml.endsWith("</configuration>"))
    }

    @Test
    fun defaultSyncPortChangesNothing() {
        assertEquals(generated, SyncthingConfig.withSyncPort(generated, 22000))
        assertEquals(setOf(8384, 22000), SyncthingConfig.usedPorts(generated))
        assertEquals(604800L, SyncthingConfig.sessionSeconds(generated))
    }

    @Test
    fun pickPortSkipsTakenAndBusy() {
        assertEquals(8386, SyncthingConfig.pickPort(8384, setOf(8384)) { it != 8385 })
        assertNull(SyncthingConfig.pickPort(8384, emptySet(), span = 3) { false })
    }
}
