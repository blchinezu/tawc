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
import java.io.FileDescriptor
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
                if (line == "NEGOTIATE_UNIX_FD") {
                    out.write("AGREE_UNIX_FD\r\n".toByteArray())
                    continue
                }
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

    /** Stands in for ScreenShares: the test is the user. */
    private class FakeShares : ScreenShareSource {
        class Asked(val pid: Int, val types: Long, val key: String?, val answer: (ScreenShareSource.Answer) -> Unit, val ended: () -> Unit)
        class FakeShare : ScreenShare {
            override val node = 57L
            override val width = 1920
            override val height = 1152
            override val key = "a-1"
            override val sourceType = ScreenCastPortal.SOURCE_WINDOW
            @Volatile var mayResume = false
            @Volatile var stopped = false
            val closedRemotes = LinkedBlockingQueue<Boolean>()
            override fun openPipeWire() = ScreenShare.Remote(FileDescriptor.out) { closedRemotes.offer(true) }
            override fun stop(mayResume: Boolean) {
                stopped = true
                this.mayResume = mayResume
            }
        }

        val asked = LinkedBlockingQueue<Asked>()
        val cancelled = LinkedBlockingQueue<Boolean>()

        override fun ask(
            pid: Int,
            types: Long,
            key: String?,
            answer: (ScreenShareSource.Answer) -> Unit,
            ended: () -> Unit,
        ): ScreenShareSource.Pending {
            asked.offer(Asked(pid, types, key, answer, ended))
            return object : ScreenShareSource.Pending {
                override fun cancel() {
                    cancelled.offer(true)
                }
            }
        }
    }

    private lateinit var bus: FakeBus
    private lateinit var sink: RecordingSink
    private lateinit var server: NotificationServer
    private lateinit var portal: SettingsPortal
    private lateinit var screenCast: ScreenCastPortal
    private lateinit var ibus: IbusPortal
    /** What the IBus portal handed the compositor: (kind, ctx, a, b). */
    private val ibusEvents = LinkedBlockingQueue<List<Int>>()
    private val shares = FakeShares()
    private val sentFds = LinkedBlockingQueue<FileDescriptor>()
    private val detached = LinkedBlockingQueue<Boolean>()
    @Volatile private var dark = true

    private fun connect(uids: List<Long> = listOf(0L), acceptUid: String = "0") {
        bus = FakeBus(acceptUid)
        bus.serve()
        val s = bus.connectClient()
        val conn = DBusConnection.open(s.getInputStream(), s.getOutputStream(), { s.close() }, uids, "test",
            attachFds = { if (it.isEmpty()) detached.offer(true) else sentFds.addAll(it) })
        sink = RecordingSink()
        screenCast = ScreenCastPortal(conn, shares, graceMs = 300)
        portal = SettingsPortal(conn, screenCast) {
            LinuxAppearance.portalValues(dark, null)
        }
        ibus = IbusPortal(conn) { kind, _, ctx, a, b -> ibusEvents.offer(listOf(kind, ctx, a, b)) }
        server = NotificationServer(
            conn, sink, "9", { ibus.handle(it) || portal.handle(it) }, { screenCast.senderGone(it); ibus.senderGone(it) },
        )
        assertTrue(server.register())
        assertTrue(portal.register())
        assertTrue(ibus.register())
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
        assertEquals(listOf("Hello", "AddMatch", "RequestName", "RequestName", "RequestName"), calls)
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

    // --- Screen sharing -----------------------------------------------------

    private fun sessionPath(name: String) = "${SettingsPortal.PATH}/session/1_9/$name"
    private val session = sessionPath("s1")

    private fun request(token: String) = "${SettingsPortal.PATH}/request/1_9/$token"

    private fun cast(member: String, sig: String, vararg body: Any?, sender: String = ":1.9") =
        bus.call(member, sig, body.toList(), sender, SettingsPortal.PATH, ScreenCastPortal.IFACE)

    private fun token(name: String) = mapOf("handle_token" to Variant("s", name))

    /** The Response signal for request [token]: its code and results. */
    private fun response(token: String): Pair<Long, Map<*, *>> {
        val m = bus.nextSignal()
        assertEquals("Response", m.member)
        assertEquals(request(token), m.path)
        assertEquals(":1.9", m.destination)
        return (m.body[0] as Long) to (m.body[1] as Map<*, *>)
    }

    /** What Firefox does up to the point where the user is asked. */
    private fun startShare(): FakeShares.Asked {
        val created = cast("CreateSession", "a{sv}", token("r1") + ("session_handle_token" to Variant("s", "s1")))
        assertEquals(listOf(request("r1")), created.body)
        assertEquals(0L to mapOf("session_handle" to Variant("s", session)), response("r1"))
        cast("SelectSources", "oa{sv}", session, token("r2") + ("types" to Variant("u", 3L)) + ("multiple" to Variant("b", false)))
        assertEquals(0L, response("r2").first)
        assertEquals(listOf(request("r3")), cast("Start", "osa{sv}", session, "", token("r3")).body)
        return shares.asked.poll(5, TimeUnit.SECONDS) ?: error("the user wasn't asked")
    }

    private fun share(): FakeShares.FakeShare {
        val asked = startShare()
        assertEquals(4242, asked.pid)
        assertEquals(3L, asked.types)
        val share = FakeShares.FakeShare()
        asked.answer(ScreenShareSource.Answer.Shared(share))
        val (code, results) = response("r3")
        assertEquals(0L, code)
        assertEquals(
            Variant("a(ua{sv})", listOf(listOf(57L, mapOf(
                "source_type" to Variant("u", 2L), "size" to Variant("(ii)", listOf(1920, 1152)))))),
            results["streams"],
        )
        return share
    }

    @Test
    fun screenCastIsAnnounced() {
        val all = bus.call("GetAll", "s", listOf(ScreenCastPortal.IFACE), path = SettingsPortal.PATH,
            iface = "org.freedesktop.DBus.Properties").body[0] as Map<*, *>
        assertEquals(Variant("u", 3L), all["AvailableSourceTypes"])
        assertEquals(Variant("u", 4L), all["version"])
    }

    @Test
    fun sharedWindowGetsToTheApp() {
        val share = share()
        val remote = cast("OpenPipeWireRemote", "oa{sv}", session, emptyMap<String, Variant>())
        assertEquals("h", remote.signature)
        assertEquals(listOf(0), remote.body)
        assertEquals(FileDescriptor.out, sentFds.poll(1, TimeUnit.SECONDS))
        // Before it is closed: the next message must not carry it again.
        assertTrue(detached.poll(1, TimeUnit.SECONDS))
        assertTrue(share.closedRemotes.poll(1, TimeUnit.SECONDS))
        assertFalse(share.stopped)
        bus.call("Close", path = session, iface = "org.freedesktop.portal.Session")
        assertTrue(share.stopped)
        // No restore token was given out: nothing may come back.
        assertFalse(share.mayResume)
    }

    @Test
    fun declinedShareIsACancel() {
        startShare().answer(ScreenShareSource.Answer.Cancelled)
        assertEquals(1L, response("r3").first)
        val remote = cast("OpenPipeWireRemote", "oa{sv}", session, emptyMap<String, Variant>())
        assertEquals("org.freedesktop.DBus.Error.InvalidArgs", remote.errorName)
        assertNull(sentFds.poll())
    }

    @Test
    fun appHearsThatTheWindowClosed() {
        val asked = startShare()
        asked.answer(ScreenShareSource.Answer.Shared(FakeShares.FakeShare()))
        response("r3")
        asked.ended()
        val closed = bus.nextSignal()
        assertEquals("Closed", closed.member)
        assertEquals(session, closed.path)
        assertEquals(":1.9", closed.destination)
    }

    @Test
    fun shareEndsWithItsApp() {
        val share = share()
        bus.send(DBusMessage(DBusMessage.SIGNAL, DBusConnection.BUS_PATH, DBusConnection.BUS, "NameOwnerChanged", "sss",
            listOf(":1.9", ":1.9", ""), sender = DBusConnection.BUS))
        repeat(50) { if (!share.stopped) Thread.sleep(20) }
        assertTrue(share.stopped)
    }

    @Test
    fun appGivingUpClosesThePicker() {
        val asked = startShare()
        bus.call("Close", path = request("r3"), iface = "org.freedesktop.portal.Request")
        assertTrue(shares.cancelled.poll(5, TimeUnit.SECONDS))
        // A pick that was already on its way shares nothing.
        val late = FakeShares.FakeShare()
        asked.answer(ScreenShareSource.Answer.Shared(late))
        assertTrue(late.stopped)
    }

    /** Chromium's way: [name]'s session, wanting a token, perhaps showing one. */
    private fun askAgain(
        name: String,
        restore: String? = null,
        sender: String = ":1.9",
        types: Long? = null,
    ): FakeShares.Asked {
        val path = sessionPath(name).replace("1_9", sender.removePrefix(":").replace('.', '_'))
        cast("CreateSession", "a{sv}", token("c") + ("session_handle_token" to Variant("s", name)), sender = sender)
        assertEquals("Response", bus.nextSignal().member)
        val options = token("d") + ("persist_mode" to Variant("u", 1L)) +
            (restore?.let { mapOf("restore_token" to Variant("s", it)) } ?: emptyMap()) +
            (types?.let { mapOf("types" to Variant("u", it)) } ?: emptyMap())
        cast("SelectSources", "oa{sv}", path, options, sender = sender)
        assertEquals("Response", bus.nextSignal().member)
        cast("Start", "osa{sv}", path, "", token("e"), sender = sender)
        return shares.asked.poll(5, TimeUnit.SECONDS) ?: error("not asked")
    }

    private fun FakeShares.Asked.shareForToken(share: FakeShares.FakeShare = FakeShares.FakeShare()): String {
        answer(ScreenShareSource.Answer.Shared(share))
        val results = bus.nextSignal().body[1] as Map<*, *>
        assertEquals(Variant("u", 1L), results["persist_mode"])
        return (results["restore_token"] as Variant).value as String
    }

    @Test
    fun restoreTokenSharesTheSameWindowOnce() {
        val first = askAgain("a")
        assertNull(first.key)
        val share = FakeShares.FakeShare()
        val restore = first.shareForToken(share)
        bus.call("Close", path = sessionPath("a"), iface = "org.freedesktop.portal.Session")
        // A screen capture has to survive until then.
        assertTrue(share.mayResume)
        assertEquals("a-1", askAgain("b", restore).key)
        assertNull("used twice", askAgain("c", restore).key)
    }

    @Test
    fun restoreTokenIsForItsAppOnly() {
        val restore = askAgain("a").shareForToken()
        assertNull(askAgain("b", restore, sender = ":1.66").key)
    }

    @Test
    fun restoreTokenExpires() {
        val restore = askAgain("a").shareForToken()
        bus.call("Close", path = sessionPath("a"), iface = "org.freedesktop.portal.Session")
        Thread.sleep(400)
        assertNull(askAgain("b", restore).key)
    }

    @Test
    fun onlyWhatTheAppWantsIsOffered() {
        // Chromium's "Entire Screen" and "Window" tabs; then no types at all.
        assertEquals(1L, askAgain("a", types = 1).types)
        assertEquals(2L, askAgain("b", types = 2).types)
        assertEquals(3L, askAgain("c").types)
    }

    @Test
    fun sessionsArePrivate() {
        share()
        val stolen = cast("OpenPipeWireRemote", "oa{sv}", session, emptyMap<String, Variant>(), sender = ":1.66")
        assertEquals("org.freedesktop.DBus.Error.InvalidArgs", stolen.errorName)
        val closed = bus.call("Close", sender = ":1.66", path = session, iface = "org.freedesktop.portal.Session")
        assertEquals("org.freedesktop.DBus.Error.UnknownObject", closed.errorName)
        assertNull(sentFds.poll())
    }

    private fun ibusCall(member: String, sig: String = "", body: List<Any?> = emptyList(), ctx: Int? = null,
                         iface: String? = null, sender: String = ":1.9"): DBusMessage =
        bus.call(
            member, sig, body, sender,
            path = if (ctx == null) IbusPortal.PATH else "/org/freedesktop/IBus/InputContext_$ctx",
            iface = iface ?: if (ctx == null) "org.freedesktop.IBus.Portal" else "org.freedesktop.IBus.InputContext",
        )

    private fun nextIbusEvent(): List<Int> = ibusEvents.poll(5, TimeUnit.SECONDS) ?: error("no IBus event")

    /** A context for client ":1.9" (pid 4242 from the fake bus); returns its number. */
    private fun ibusContext(): Int {
        val reply = ibusCall("CreateInputContext", "s", listOf("QIBusInputContext"))
        assertEquals(DBusMessage.METHOD_RETURN, reply.type)
        val path = reply.body[0] as String
        val ctx = path.substringAfterLast('_').toInt()
        assertEquals(listOf(IbusPortal.CREATED, ctx, 4242, 0), nextIbusEvent())
        return ctx
    }

    @Test
    fun ibusPassesContextCallsOn() {
        val ctx = ibusContext()
        ibusCall("SetCapabilities", "u", listOf(9L), ctx)
        assertEquals(listOf(IbusPortal.CAPABILITIES, ctx, 9, 0), nextIbusEvent())
        ibusCall("FocusIn", ctx = ctx)
        assertEquals(listOf(IbusPortal.FOCUS, ctx, 1, 0), nextIbusEvent())
        ibusCall("Reset", ctx = ctx)
        assertEquals(listOf(IbusPortal.RESET, ctx, 0, 0), nextIbusEvent())
        // Content type is a property, as libibus sets it.
        ibusCall(
            "Set", "ssv", listOf("org.freedesktop.IBus.InputContext", "ContentType", Variant("(uu)", listOf(8L, 0L))),
            ctx, iface = "org.freedesktop.DBus.Properties",
        )
        assertEquals(listOf(IbusPortal.CONTENT_TYPE, ctx, 8, 0), nextIbusEvent())
        val got = ibusCall(
            "Get", "ss", listOf("org.freedesktop.IBus.InputContext", "ContentType"), ctx, iface = "org.freedesktop.DBus.Properties",
        )
        assertEquals(Variant("(uu)", listOf(8L, 0L)), got.body[0])
        // No engine: keys go on.
        assertEquals(listOf(false), ibusCall("ProcessKeyEvent", "uuu", listOf(97L, 30L, 0L), ctx).body)
        ibusCall("FocusOut", ctx = ctx)
        assertEquals(listOf(IbusPortal.FOCUS, ctx, 0, 0), nextIbusEvent())
        ibusCall("Destroy", ctx = ctx, iface = "org.freedesktop.IBus.Service")
        assertEquals(listOf(IbusPortal.DESTROYED, ctx, 0, 0), nextIbusEvent())
    }

    @Test
    fun ibusContextsAreTheirOwners() {
        val ctx = ibusContext()
        val other = ibusCall("FocusIn", ctx = ctx, sender = ":1.10")
        assertEquals(DBusMessage.ERROR, other.type)
        assertEquals("org.freedesktop.DBus.Error.AccessDenied", other.errorName)
        assertEquals(DBusMessage.ERROR, ibusCall("FocusIn", ctx = ctx + 100).type)
        assertTrue(ibusEvents.isEmpty())
    }

    @Test
    fun ibusTextGoesToTheOwnerBeforeLaterReplies() {
        val ctx = ibusContext()
        IbusPortal.signal(IbusPortal.SIGNAL_COMMIT, ibus.id, ctx, "hé", 0, 0)
        // A key the client asks about after the commit: its reply comes second.
        val key = bus.send(
            DBusMessage(
                DBusMessage.METHOD_CALL, "/org/freedesktop/IBus/InputContext_$ctx", "org.freedesktop.IBus.InputContext",
                "ProcessKeyEvent", "uuu", listOf(65293L, 28L, 0L), destination = IbusPortal.NAME, sender = ":1.9",
            ),
        )
        val first = bus.received.poll(5, TimeUnit.SECONDS)!!
        assertEquals(DBusMessage.SIGNAL, first.type)
        assertEquals("CommitText", first.member)
        assertEquals(":1.9", first.destination)
        assertEquals(IbusPortal.ibusText("hé"), first.body[0])
        val second = bus.received.poll(5, TimeUnit.SECONDS)!!
        assertEquals(key, second.replySerial)
        IbusPortal.signal(IbusPortal.SIGNAL_PREEDIT, ibus.id, ctx, "ab", 2, 1)
        val preedit = bus.nextSignal()
        assertEquals("UpdatePreeditText", preedit.member)
        assertEquals(listOf(IbusPortal.ibusText("ab"), 2L, true), preedit.body)
        IbusPortal.signal(IbusPortal.SIGNAL_DELETE, ibus.id, ctx, "", -2, 2)
        assertEquals(listOf<Any>(-2, 2L), bus.nextSignal().body)
    }

    @Test
    fun ibusContextsGoWithTheirOwner() {
        val ctx = ibusContext()
        bus.send(
            DBusMessage(
                DBusMessage.SIGNAL, DBusConnection.BUS_PATH, DBusConnection.BUS, "NameOwnerChanged", "sss",
                listOf(":1.9", ":1.9", ""), sender = DBusConnection.BUS,
            ),
        )
        assertEquals(listOf(IbusPortal.DESTROYED, ctx, 0, 0), nextIbusEvent())
    }
}
