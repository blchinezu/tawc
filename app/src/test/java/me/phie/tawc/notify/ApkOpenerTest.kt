package me.phie.tawc.notify

import me.phie.tawc.apk.ApkOpener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** [ApkOpener], called as GLib's programs and `open-apk` do. */
class ApkOpenerTest {
    private val bus = FakeBus()
    private val opened = LinkedBlockingQueue<List<String>>()
    private lateinit var conn: DBusConnection

    @Before
    fun connect() {
        bus.serve()
        val socket = bus.connectClient()
        conn = DBusConnection.open(socket.getInputStream(), socket.getOutputStream(), { socket.close() }, listOf(0L), "test")
        val opener = ApkOpener(conn) { opened += it }
        conn.handler = { opener.handle(it) }
        assertTrue(opener.register())
    }

    @After
    fun close() {
        conn.close()
        bus.close()
    }

    private fun call(path: String, iface: String, member: String, sig: String, vararg body: Any?): DBusMessage {
        bus.send(DBusMessage(DBusMessage.METHOD_CALL, path = path, iface = iface, member = member, signature = sig, body = body.toList(), destination = ":1.1", sender = ":1.9"))
        return bus.received.poll(5, TimeUnit.SECONDS)!!
    }

    @Test
    fun filesFromAFileManager() {
        val r = call("/me/phie/tawc/ApkInstaller", "org.freedesktop.Application", "Open", "asa{sv}", listOf("file:///root/a%20b.apk", "file:///x.xapk"), emptyMap<String, Any>())
        assertEquals(DBusMessage.METHOD_RETURN, r.type)
        assertEquals(listOf("file:///root/a%20b.apk", "file:///x.xapk"), opened.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun oneFromTheCommand() {
        call("/me/phie/tawc/ApkInstaller", ApkOpener.NAME, "Open", "s", "/root/x.apk")
        assertEquals(listOf("/root/x.apk"), opened.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun nothingToOpen() {
        assertEquals(DBusMessage.METHOD_RETURN, call("/me/phie/tawc/ApkInstaller", "org.freedesktop.Application", "Activate", "a{sv}", emptyMap<String, Any>()).type)
        assertEquals(DBusMessage.ERROR, call("/me/phie/tawc/ApkInstaller", "org.freedesktop.Application", "Open", "").type)
        assertEquals(DBusMessage.ERROR, call("/me/phie/tawc/ApkInstaller", "org.freedesktop.Application", "Sing", "").type)
        assertNull(opened.poll())
    }
}
