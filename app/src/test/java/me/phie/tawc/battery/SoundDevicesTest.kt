package me.phie.tawc.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SoundDevicesTest {
    @Test
    fun `only apps with a device of their own count`() {
        fun client(id: Int, pid: Int) =
            """{"id":$id,"type":"PipeWire:Interface:Client","info":{"props":{"pipewire.sec.pid":$pid}}}"""
        fun node(id: Int, client: Int, kind: String) =
            """{"id":$id,"type":"PipeWire:Interface:Node","info":{"props":{"client.id":$client,"media.class":"$kind"}}}"""
        val dump = listOf(
            client(30, 100), client(31, 200), client(32, 300),
            node(40, 30, "Audio/Sink"), node(41, 31, "Audio/Source/Virtual"), node(42, 32, "Stream/Output/Audio"),
            """{"id":50,"type":"PipeWire:Interface:Node","info":null}""",
            """{"id":51,"type":"PipeWire:Interface:Node","info":{"props":{"node.name":"Dummy-Driver"}}}""",
        ).joinToString(",", "[", "]")
        assertEquals(setOf(100, 200), SoundDevices.owners(dump))
        assertNull(SoundDevices.owners("can't connect"))
    }
}
