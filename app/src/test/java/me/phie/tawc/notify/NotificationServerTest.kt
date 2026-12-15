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
    private lateinit var portal: SettingsPortal
    @Volatile private var dark = true

    private fun connect(uids: List<Long> = listOf(0L), acceptUid: String = "0") {
        bus = FakeBus(acceptUid)
        bus.serve()
        val s = bus.connectClient()
        val conn = DBusConnection.open(s.getInputStream(), s.getOutputStream(), { s.close() }, uids, "test")
        sink = RecordingSink()
        portal = SettingsPortal(conn) {
            LinuxAppearance.portalValues(dark, null)
        }
        server = NotificationServer(conn, sink, "9", portal::handle)
        assertTrue(server.register())
        assertTrue(portal.register())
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
        assertEquals(listOf("Hello", "AddMatch", "RequestName", "RequestName"), calls)
    }

    private fun portalCall(member: String, sig: String = "", body: List<Any?> = emptyList(), iface: String? = SettingsPortal.IFACE) =
        bus.call(member, sig, body, path = SettingsPortal.PATH, iface = iface)

    @Test
    fun portalAnswersSettings() {
        assertEquals(Variant("u", 1L), portalCall("ReadOne", "ss", listOf(SettingsPortal.APPEARANCE, "color-scheme")).body[0])
        // Version 1's Read wraps the value once more.
        assertEquals(Variant("v", Variant("u", 1L)), portalCall("Read", "ss", listOf(SettingsPortal.APPEARANCE, "color-scheme")).body[0])
        val all = portalCall("ReadAll", "as", listOf(listOf("org.freedesktop.*"))).body[0] as Map<*, *>
        assertEquals(setOf(SettingsPortal.APPEARANCE), all.keys)
        // GTK 4 would otherwise fall back to its nonexistent "gnome" icon theme
        // and to the "simple" input method, which never asks for a keyboard.
        assertEquals(
            mapOf(
                SettingsPortal.GNOME_INTERFACE to mapOf(
                    "icon-theme" to Variant("s", "Adwaita"),
                    "gtk-im-module" to Variant("s", ""),
                ),
            ),
            portalCall("ReadAll", "as", listOf(listOf("org.gnome.*"))).body[0],
        )
        val missing = portalCall("ReadOne", "ss", listOf(SettingsPortal.APPEARANCE, "nope"))
        assertEquals("org.freedesktop.portal.Error.NotFound", missing.errorName)
        val version = portalCall("Get", "ss", listOf(SettingsPortal.IFACE, "version"), iface = "org.freedesktop.DBus.Properties")
        assertEquals(Variant("u", 2L), version.body[0])
        // Other portals are absent, so toolkits fall back (Chromium's file chooser asks this).
        val chooser = portalCall("Get", "ss", listOf("org.freedesktop.portal.FileChooser", "version"), iface = "org.freedesktop.DBus.Properties")
        assertEquals("org.freedesktop.DBus.Error.UnknownInterface", chooser.errorName)
        val open = portalCall("OpenFile", "ssa{sv}", listOf("", "t", emptyMap<String, Variant>()), iface = "org.freedesktop.portal.FileChooser")
        assertEquals("org.freedesktop.DBus.Error.UnknownInterface", open.errorName)
    }

    @Test
    fun portalSignalsChanges() {
        dark = false
        portal.update()
        val sig = bus.nextSignal()
        assertEquals("SettingChanged", sig.member)
        assertEquals(SettingsPortal.PATH, sig.path)
        assertEquals(listOf(SettingsPortal.APPEARANCE, "color-scheme", Variant("u", 2L)), sig.body)
        // Nothing changed: nothing sent; the next signal is the next change.
        portal.update()
        dark = true
        portal.update()
        assertEquals(Variant("u", 1L), bus.nextSignal().body[2])
    }

    @Test
    fun portalGlobsAndDiffs() {
        assertTrue(SettingsPortal.matches(emptyList(), "a.b"))
        assertTrue(SettingsPortal.matches(listOf("org.freedesktop.*"), "org.freedesktop.appearance"))
        assertFalse(SettingsPortal.matches(listOf("org.freedesktop.appearance"), "org.freedesktop.other"))
        val a = mapOf("ns" to mapOf("k" to Variant("u", 1L), "same" to Variant("s", "x")))
        val b = mapOf("ns" to mapOf("k" to Variant("u", 2L), "same" to Variant("s", "x")))
        assertEquals(listOf(Triple("ns", "k", Variant("u", 2L))), SettingsPortal.changes(a, b))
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
