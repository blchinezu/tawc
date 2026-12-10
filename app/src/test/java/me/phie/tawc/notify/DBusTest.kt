package me.phie.tawc.notify

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DBusTest {

    private fun roundTrip(sig: String, values: List<Any?>): List<Any?> {
        val bytes = DBusWriter().apply { write(sig, values) }.toByteArray()
        val r = DBusReader(bytes, 0, bytes.size, true)
        val out = r.read(sig)
        assertEquals("consumed everything", bytes.size, r.pos)
        return out
    }

    @Test
    fun splitsSignatures() {
        assertEquals(listOf("s", "u", "a{sv}", "(iiibiiay)", "aas", "i"), DBusSig.split("sua{sv}(iiibiiay)aasi"))
        assertEquals(emptyList<String>(), DBusSig.split(""))
        for (bad in listOf("a", "(i", "a{s", "z")) {
            try {
                DBusSig.split(bad)
                fail("accepted '$bad'")
            } catch (_: DBusException) {
            }
        }
    }

    @Test
    fun basicTypesRoundTrip() {
        val values = listOf(200, true, -3, 65000, -7, 4_000_000_000L, -5L, 1.5, "héllo", "/a/b", "a{sv}")
        assertEquals(values, roundTrip("ybnqiuxdsog", values))
    }

    @Test
    fun notifyArgumentsRoundTrip() {
        val pixels = ByteArray(2 * 1 * 4) { it.toByte() }
        val hints = linkedMapOf<String, Any?>(
            "urgency" to Variant("y", 2),
            "desktop-entry" to Variant("s", "firefox"),
            "image-data" to Variant("(iiibiiay)", listOf(2, 1, 8, true, 8, 4, pixels)),
        )
        val args = listOf("Firefox", 0L, "", "Title", "Body", listOf("default", "Activate", "x", "Do it"), hints, -1)
        val out = roundTrip("susssasa{sv}i", args)
        assertEquals(args.take(6), out.take(6))
        assertEquals(-1, out[7])
        val outHints = out[6] as Map<*, *>
        assertEquals(listOf("urgency", "desktop-entry", "image-data"), outHints.keys.toList())
        assertEquals(Variant("y", 2), outHints["urgency"])
        val image = (outHints["image-data"] as Variant).value as List<*>
        assertEquals(listOf(2, 1, 8, true, 8, 4), image.take(6))
        assertArrayEquals(pixels, image[6] as ByteArray)
    }

    @Test
    fun emptyArraysStillAlignTheirFirstElement() {
        // u32 length, then padding to 8 for the (absent) struct.
        val bytes = DBusWriter().apply { write("ya(yv)", listOf(1, emptyList<Any>())) }.toByteArray()
        assertEquals(8, bytes.size)
        assertEquals(listOf(1, emptyList<Any>()), roundTrip("ya(yv)", listOf(1, emptyList<Any>())))
    }

    @Test
    fun messageRoundTrip() {
        val msg = DBusMessage(
            DBusMessage.METHOD_CALL, "/org/freedesktop/Notifications", "org.freedesktop.Notifications",
            "Notify", "su", listOf("x", 7L), destination = "org.freedesktop.Notifications", sender = ":1.4",
        )
        val bytes = msg.encode(42)
        assertEquals(bytes.size.toLong(), DBusMessage.length(bytes.copyOf(16)))
        val back = DBusMessage.decode(bytes)
        assertEquals(DBusMessage.METHOD_CALL, back.type)
        assertEquals(42L, back.serial)
        assertEquals(msg.path, back.path)
        assertEquals(msg.iface, back.iface)
        assertEquals(msg.member, back.member)
        assertEquals(msg.destination, back.destination)
        assertEquals(":1.4", back.sender)
        assertEquals("su", back.signature)
        assertEquals(listOf("x", 7L), back.body)
        assertNull(back.replySerial)
    }

    @Test
    fun decodesBigEndianMessages() {
        // A METHOD_RETURN for serial 5 with body "u" = 9, built by hand.
        val b = java.io.ByteArrayOutputStream()
        fun u32(v: Int) = b.write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
        b.write('B'.code); b.write(2); b.write(0); b.write(1)
        u32(4) // body length
        u32(1) // serial
        // Fields: (5, <u 5>), (8, <g "u">) -> 8 + 4 bytes, padded to 8 between.
        u32(15)
        b.write(byteArrayOf(5, 1, 'u'.code.toByte(), 0)); u32(5)
        b.write(byteArrayOf(8, 1, 'g'.code.toByte(), 0, 1, 'u'.code.toByte(), 0))
        b.write(byteArrayOf(0)) // pad header to 32
        u32(9)
        val msg = DBusMessage.decode(b.toByteArray())
        assertEquals(DBusMessage.METHOD_RETURN, msg.type)
        assertEquals(5L, msg.replySerial)
        assertEquals(listOf(9L), msg.body)
    }

    @Test
    fun rejectsTruncatedBodies() {
        val bytes = DBusMessage(DBusMessage.SIGNAL, "/a", "a.b", "C", "s", listOf("hello")).encode(1)
        try {
            DBusMessage.decode(bytes.copyOf(bytes.size - 2))
            fail("accepted a truncated message")
        } catch (e: DBusException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }
}
