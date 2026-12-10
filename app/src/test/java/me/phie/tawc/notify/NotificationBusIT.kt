package me.phie.tawc.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * Serves notifications on a real session bus while real clients
 * (libnotify's notify-send, gdbus) talk to it. Skipped unless
 * TAWC_DBUS_TEST_SOCKET is set; scripts/test-notifications.sh starts
 * the bus and the clients on the host and runs this in the build
 * container. It runs until the script touches TAWC_DBUS_TEST_DONE.
 */
class NotificationBusIT {

    @Test
    fun servesRealClients() {
        val socket = System.getenv("TAWC_DBUS_TEST_SOCKET")
        assumeTrue("TAWC_DBUS_TEST_SOCKET not set", socket != null)
        val done = File(System.getenv("TAWC_DBUS_TEST_DONE")!!)
        val uid = System.getenv("TAWC_DBUS_TEST_UID")!!.toLong()

        // JDK 16+ Unix sockets, by reflection: android.jar lacks them.
        val family = Class.forName("java.net.StandardProtocolFamily").getField("UNIX").get(null) as ProtocolFamily
        val address = Class.forName("java.net.UnixDomainSocketAddress")
            .getMethod("of", String::class.java).invoke(null, socket) as SocketAddress
        val channel = SocketChannel::class.java.getMethod("open", ProtocolFamily::class.java)
            .invoke(null, family) as SocketChannel
        channel.connect(address)
        val conn = DBusConnection.open(
            Channels.newInputStream(channel), Channels.newOutputStream(channel), { channel.close() }, listOf(uid),
        )
        val shown = ConcurrentLinkedQueue<LinuxNotification>()
        val withdrawn = ConcurrentLinkedQueue<Long>()
        lateinit var server: NotificationServer
        server = NotificationServer(conn, object : NotificationServer.Sink {
            override fun show(n: LinuxNotification) {
                shown += n
                // Stand-in for a user tap, for `notify-send --wait`.
                if (n.summary == "click-me") thread { Thread.sleep(300); server.invoke(n.id, "default", "tok-1") }
                if (n.summary == "button-me") thread { Thread.sleep(300); server.invoke(n.id, "yes", null) }
            }
            override fun withdraw(id: Long) {
                withdrawn += id
            }
        }, "it")
        assertTrue(server.register())
        File(done.parentFile, "ready").writeText("1")

        val deadline = System.currentTimeMillis() + 300_000
        while (!done.exists() && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertTrue("the client script never finished", done.exists())
        server.close()

        val bySummary = shown.associateBy { it.summary }
        val hello = bySummary.getValue("hello")
        assertEquals("TestApp", hello.appName)
        assertEquals("world", hello.body)
        assertTrue(bySummary.getValue("click-me").clickable)
        assertEquals(listOf("yes" to "Yes", "no" to "No"), bySummary.getValue("button-me").buttons)
        val r2 = bySummary.getValue("r2")
        assertTrue(r2.replaced)
        assertEquals(bySummary.getValue("r1").id, r2.id)
        assertTrue(r2.id in withdrawn)
        val img = bySummary.getValue("image")
        assertEquals("app.desktop", img.desktopEntry)
        assertEquals(2, img.urgency)
        assertEquals(listOf(0xff102030.toInt(), 0x80405060.toInt()), img.image!!.toArgb()!!.toList())
        assertEquals("/some/icon.png", bySummary.getValue("icon").imagePath)
        File(done.parentFile, "jvm-ok").writeText("1")
    }
}
