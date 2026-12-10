package me.phie.tawc.notify

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [NotificationServer] against a fake bus on a loopback socket: the
 * fake answers the bus's own methods and lets the test act as a client.
 */
class NotificationServerTest {

    private class FakeBus(private val acceptUid: String = "0") {
        private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private lateinit var socket: Socket
        private lateinit var out: OutputStream
        private var serial = 1000L
        /** Messages from the server that aren't for the bus itself. */
        val received = LinkedBlockingQueue<DBusMessage>()
        val busCalls = LinkedBlockingQueue<DBusMessage>()

        fun connectClient(): Socket = Socket(InetAddress.getLoopbackAddress(), listener.localPort)

        fun serve() = thread(isDaemon = true) {
            socket = listener.accept()
            out = socket.getOutputStream()
            val ins = DataInputStream(socket.getInputStream())
            check(ins.read() == 0)
            while (true) {
                val line = readLine(ins)
                if (line == "BEGIN") break
                val uid = line.removePrefix("AUTH EXTERNAL ").chunked(2).map { it.toInt(16).toChar() }.joinToString("")
                out.write((if (uid == acceptUid) "OK 0123456789abcdef\r\n" else "REJECTED EXTERNAL\r\n").toByteArray())
            }
            try {
                val head = ByteArray(16)
                while (true) {
                    ins.readFully(head)
                    val bytes = head.copyOf(DBusMessage.length(head).toInt())
                    ins.readFully(bytes, 16, bytes.size - 16)
                    val msg = DBusMessage.decode(bytes)
                    if (msg.destination == DBusConnection.BUS) answerBus(msg) else received.offer(msg)
                }
            } catch (_: Exception) {
            }
        }

        private fun readLine(ins: DataInputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = ins.read()
                if (b == '\n'.code || b < 0) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }

        private fun answerBus(call: DBusMessage) {
            busCalls.offer(call)
            val (sig, body) = when (call.member) {
                "Hello" -> "s" to listOf(":1.1")
                "RequestName" -> "u" to listOf(1L)
                "GetConnectionUnixProcessID" -> "u" to listOf(4242L)
                else -> "" to emptyList()
            }
            send(DBusMessage(DBusMessage.METHOD_RETURN, signature = sig, body = body, replySerial = call.serial,
                destination = ":1.1", sender = DBusConnection.BUS))
        }

        @Synchronized
        fun send(msg: DBusMessage): Long {
            val s = ++serial
            out.write(msg.encode(s))
            out.flush()
            return s
        }

        /** Call the server as client [sender] and return its reply. */
        fun call(member: String, sig: String = "", body: List<Any?> = emptyList(), sender: String = ":1.9",
                 path: String = NotificationServer.PATH, iface: String? = NotificationServer.IFACE): DBusMessage {
            val s = send(DBusMessage(DBusMessage.METHOD_CALL, path, iface, member, sig, body,
                destination = NotificationServer.NAME, sender = sender))
            while (true) {
                val m = received.poll(5, TimeUnit.SECONDS) ?: error("no reply to $member")
                if (m.replySerial == s) return m
            }
        }

        fun nextSignal(): DBusMessage {
            while (true) {
                val m = received.poll(5, TimeUnit.SECONDS) ?: error("no signal")
                if (m.type == DBusMessage.SIGNAL) return m
            }
        }

        fun close() {
            runCatching { socket.close() }
            runCatching { listener.close() }
        }
    }

    private class RecordingSink : NotificationServer.Sink {
        val shown = LinkedBlockingQueue<LinuxNotification>()
        val withdrawn = LinkedBlockingQueue<Long>()
        override fun show(n: LinuxNotification) {
            shown.offer(n)
        }
        override fun withdraw(id: Long) {
            withdrawn.offer(id)
        }
    }

    private lateinit var bus: FakeBus
    private lateinit var sink: RecordingSink
    private lateinit var server: NotificationServer

    private fun connect(uids: List<Long> = listOf(0L), acceptUid: String = "0") {
        bus = FakeBus(acceptUid)
        bus.serve()
        val s = bus.connectClient()
        val conn = DBusConnection.open(s.getInputStream(), s.getOutputStream(), { s.close() }, uids, "test")
        sink = RecordingSink()
        server = NotificationServer(conn, sink, "9")
        assertTrue(server.register())
    }

    @Before
    fun setUp() = connect()

    @After
    fun tearDown() {
        server.close()
        bus.close()
    }

    private fun notifyArgs(
        summary: String,
        actions: List<String> = emptyList(),
        hints: Map<String, Variant> = emptyMap(),
        replaces: Long = 0,
    ) = listOf("Firefox", replaces, "", summary, "body text", actions, hints, -1)

    private fun notify(summary: String, actions: List<String> = emptyList(), hints: Map<String, Variant> = emptyMap(),
                       replaces: Long = 0, sender: String = ":1.9"): Long {
        val reply = bus.call("Notify", "susssasa{sv}i", notifyArgs(summary, actions, hints, replaces), sender)
        assertEquals(DBusMessage.METHOD_RETURN, reply.type)
        return reply.body[0] as Long
    }

    @Test
    fun registersAndWatchesSenders() {
        val calls = generateSequence { bus.busCalls.poll() }.map { it.member }.toList()
        assertEquals(listOf("Hello", "AddMatch", "RequestName"), calls)
    }

    @Test
    fun answersCapabilitiesAndInfo() {
        val caps = bus.call("GetCapabilities").body[0] as List<*>
        assertTrue("actions" in caps && "body" in caps && "persistence" in caps)
        assertFalse("body-markup" in caps)
        assertEquals(listOf("TAWC", "TAWC", "9", "1.2"), bus.call("GetServerInformation").body)
        assertEquals(DBusMessage.METHOD_RETURN, bus.call("Ping", iface = "org.freedesktop.DBus.Peer").type)
        val err = bus.call("Frobnicate")
        assertEquals(DBusMessage.ERROR, err.type)
        assertEquals("org.freedesktop.DBus.Error.UnknownMethod", err.errorName)
        assertEquals(DBusMessage.ERROR, bus.call("GetCapabilities", path = "/elsewhere").type)
        assertEquals(DBusMessage.ERROR, bus.call("Notify", "s", listOf("wrong")).type)
    }

    @Test
    fun notifyShowsAndReplaces() {
        val hints = mapOf(
            "desktop-entry" to Variant("s", "firefox"),
            "urgency" to Variant("y", 2),
            "suppress-sound" to Variant("b", true),
            "image-data" to Variant("(iiibiiay)", listOf(1, 1, 4, true, 8, 4, byteArrayOf(1, 2, 3, 4))),
        )
        val id = notify("hi", listOf("default", "Activate", "a-moz", "Reply", "b-moz", "Mute"), hints)
        assertEquals(1L, id)
        val n = sink.shown.poll(5, TimeUnit.SECONDS)!!
        assertEquals("Firefox", n.appName)
        assertEquals("firefox", n.desktopEntry)
        assertEquals("hi", n.summary)
        assertEquals("body text", n.body)
        assertTrue(n.clickable)
        assertEquals(listOf("a-moz" to "Reply", "b-moz" to "Mute"), n.buttons)
        assertEquals(2, n.urgency)
        assertTrue(n.silent)
        assertFalse(n.replaced)
        assertNotNull(n.image)
        assertNull(n.imagePath)
        assertEquals(4242, server.pidOf(id))

        assertEquals(id, notify("again", replaces = id))
        assertTrue(sink.shown.poll(5, TimeUnit.SECONDS)!!.replaced)
        // An unknown id to replace gets a fresh one.
        assertEquals(2L, notify("new", replaces = 77))
    }

    @Test
    fun imagePathAndSenderPidHints() {
        notify("p", hints = mapOf("image-path" to Variant("s", "/tmp/icon.png"), "sender-pid" to Variant("x", 77L)))
        val n = sink.shown.poll(5, TimeUnit.SECONDS)!!
        assertEquals("/tmp/icon.png", n.imagePath)
        assertFalse(n.clickable)
        assertEquals(77, server.pidOf(n.id))
    }

    @Test
    fun closeNotificationWithdrawsAndSignals() {
        val id = notify("x")
        sink.shown.poll(5, TimeUnit.SECONDS)
        assertEquals(DBusMessage.METHOD_RETURN, bus.call("CloseNotification", "u", listOf(id)).type)
        assertEquals(id, sink.withdrawn.poll(5, TimeUnit.SECONDS))
        val sig = bus.nextSignal()
        assertEquals("NotificationClosed", sig.member)
        assertEquals(listOf(id, 3L), sig.body)
        assertEquals(":1.9", sig.destination)
        assertFalse(server.isLive(id))
    }

    @Test
    fun invokeSendsTokenThenActionThenClosed() {
        val id = notify("x", listOf("default", "Open"))
        assertTrue(server.isLive(id))
        assertTrue(server.invoke(id, "default", "tok"))
        val token = bus.nextSignal()
        assertEquals("ActivationToken", token.member)
        assertEquals(listOf(id, "tok"), token.body)
        val action = bus.nextSignal()
        assertEquals("ActionInvoked", action.member)
        assertEquals(listOf(id, "default"), action.body)
        val closed = bus.nextSignal()
        assertEquals("NotificationClosed", closed.member)
        assertEquals(listOf(id, 2L), closed.body)
        assertFalse(server.isLive(id))
        assertFalse(server.invoke(id, "default", null))
    }

    @Test
    fun invokeOfAnUnregisteredActionOnlyCloses() {
        val id = notify("x")
        assertFalse(server.invoke(id, "default", "tok"))
        assertEquals("NotificationClosed", bus.nextSignal().member)
    }

    @Test
    fun dismissSignalsClosed() {
        val id = notify("x", listOf("default", "Open"))
        server.dismissed(id)
        val sig = bus.nextSignal()
        assertEquals("NotificationClosed", sig.member)
        assertEquals(listOf(id, 2L), sig.body)
    }

    @Test
    fun senderLeavingEndsLiveness() {
        val id = notify("x", listOf("default", "Open"), sender = ":1.20")
        assertTrue(server.isLive(id))
        bus.send(DBusMessage(DBusMessage.SIGNAL, DBusConnection.BUS_PATH, DBusConnection.BUS, "NameOwnerChanged",
            "sss", listOf(":1.20", ":1.20", ""), sender = DBusConnection.BUS))
        // Ordering: a later call is handled after the signal.
        bus.call("GetCapabilities")
        assertFalse(server.isLive(id))
    }

    @Test
    fun authFallsBackToTheNextUid() {
        server.close()
        bus.close()
        connect(uids = listOf(0L, 1234L), acceptUid = "1234")
        assertEquals(DBusMessage.METHOD_RETURN, bus.call("GetCapabilities").type)
    }
}
