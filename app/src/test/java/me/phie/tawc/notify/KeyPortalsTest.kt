package me.phie.tawc.notify

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** [GlobalShortcutsPortal] and [RemoteDesktopPortal], called as KeePassXC 2.8 does. */
class KeyPortalsTest {
    private class Keeper : ShortcutKeeper {
        val sessions = LinkedBlockingQueue<ShortcutKeeper.Session>()
        val gone = LinkedBlockingQueue<ShortcutKeeper.Session>()
        val asked = LinkedBlockingQueue<Pair<List<WantedShortcut>, (List<PortalShortcut>?) -> Unit>>()
        @Volatile var known = emptyList<PortalShortcut>()
        override fun opened(session: ShortcutKeeper.Session) { sessions += session }
        override fun closed(session: ShortcutKeeper.Session) { gone += session }
        override fun known(session: ShortcutKeeper.Session) = known
        override fun ask(session: ShortcutKeeper.Session, wanted: List<WantedShortcut>, done: (List<PortalShortcut>?) -> Unit) {
            asked += wanted to done
        }
    }

    private class Typer : KeyTyper {
        val asked = LinkedBlockingQueue<(Boolean?) -> Unit>()
        val keys = LinkedBlockingQueue<Triple<KeyTyper.Key, Boolean, (String?) -> Unit>>()
        val gone = LinkedBlockingQueue<Int>()
        override fun ask(session: KeyTyper.Session, answer: (Boolean?) -> Unit) { asked += answer }
        override fun key(session: KeyTyper.Session, key: KeyTyper.Key, pressed: Boolean, done: (String?) -> Unit) {
            keys += Triple(key, pressed, done)
        }
        override fun closed(session: KeyTyper.Session) { gone += session.pid }
    }

    private val bus = FakeBus()
    private val keeper = Keeper()
    private val typer = Typer()
    private lateinit var conn: DBusConnection

    @Before
    fun connect() {
        bus.serve()
        val socket = bus.connectClient()
        conn = DBusConnection.open(socket.getInputStream(), socket.getOutputStream(), { socket.close() }, listOf(0L), "test")
        val portal = SettingsPortal(conn, null, GlobalShortcutsPortal(conn, keeper), RemoteDesktopPortal(conn, typer)) { emptyMap() }
        conn.handler = { portal.handle(it) }
    }

    @After
    fun close() {
        conn.close()
        bus.close()
    }

    private val session = "${SettingsPortal.PATH}/session/1_9/s1"
    private fun request(token: String) = "${SettingsPortal.PATH}/request/1_9/$token"
    private fun token(name: String) = mapOf("handle_token" to Variant("s", name))
    private fun keys(member: String, sig: String, vararg body: Any?, sender: String = ":1.9") =
        bus.call(member, sig, body.toList(), sender, SettingsPortal.PATH, GlobalShortcutsPortal.IFACE)
    private fun remote(member: String, sig: String, vararg body: Any?, sender: String = ":1.9") =
        bus.call(member, sig, body.toList(), sender, SettingsPortal.PATH, RemoteDesktopPortal.IFACE)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: error("nothing came")

    private fun response(token: String): Pair<Long, Map<*, *>> {
        val m = bus.nextSignal()
        assertEquals("Response", m.member)
        assertEquals(request(token), m.path)
        assertEquals(":1.9", m.destination)
        return (m.body[0] as Long) to (m.body[1] as Map<*, *>)
    }

    private fun create(call: (String, String, Map<String, Variant>) -> DBusMessage) {
        assertEquals(listOf(request("c")), call("CreateSession", "a{sv}", token("c") + ("session_handle_token" to Variant("s", "s1"))).body)
        assertEquals(0L to mapOf("session_handle" to Variant("s", session)), response("c"))
    }

    private fun told(about: String, trigger: String) =
        mapOf("description" to Variant("s", about), "trigger_description" to Variant("s", trigger))

    private val wanted = listOf(listOf("autotype", mapOf("description" to Variant("s", "Trigger global Auto-Type"))))

    @Test
    fun announced() {
        fun all(iface: String) = bus.call("GetAll", "s", listOf(iface), path = SettingsPortal.PATH, iface = "org.freedesktop.DBus.Properties").body[0]
        assertEquals(mapOf("version" to Variant("u", 2L)), all(GlobalShortcutsPortal.IFACE))
        assertEquals(mapOf("version" to Variant("u", 1L), "AvailableDeviceTypes" to Variant("u", 1L)), all(RemoteDesktopPortal.IFACE))
    }

    @Test
    fun theUserChoosesOnce() {
        create { m, s, b -> keys(m, s, b) }
        val live = keeper.sessions.next()
        assertEquals(4242, live.pid)
        assertEquals(listOf(request("b")), keys("BindShortcuts", "oa(sa{sv})sa{sv}", session, wanted, "", token("b")).body)
        val (asked, done) = keeper.asked.next()
        assertEquals(listOf(WantedShortcut("autotype", "Trigger global Auto-Type", "")), asked)
        done(listOf(PortalShortcut("autotype", "Trigger global Auto-Type", "Ctrl+Alt+A")))
        val bound = Variant("a(sa{sv})", listOf(listOf("autotype", told("Trigger global Auto-Type", "Ctrl+Alt+A"))))
        assertEquals(0L to mapOf("shortcuts" to bound), response("b"))

        // The next time it starts.
        keeper.known = listOf(PortalShortcut("autotype", "Trigger global Auto-Type", "Ctrl+Alt+A"))
        keys("ListShortcuts", "oa{sv}", session, token("l"))
        assertEquals(0L to mapOf("shortcuts" to bound), response("l"))
        keys("BindShortcuts", "oa(sa{sv})sa{sv}", session, wanted, "", token("b2"))
        assertEquals(0L to mapOf("shortcuts" to bound), response("b2"))
        assertEquals(0, keeper.asked.size)
    }

    @Test
    fun noKeysIsAnAnswerToo() {
        create { m, s, b -> keys(m, s, b) }
        keeper.known = listOf(PortalShortcut("autotype", "Trigger", null))
        keys("BindShortcuts", "oa(sa{sv})sa{sv}", session, wanted, "", token("b"))
        assertEquals(0L to mapOf("shortcuts" to Variant("a(sa{sv})", emptyList<Any>())), response("b"))
        // Its own settings button.
        assertEquals(DBusMessage.METHOD_RETURN, keys("ConfigureShortcuts", "osa{sv}", session, "", token("x")).type)
        assertEquals("autotype", keeper.asked.next().first.single().id)
    }

    /** Android hides it from `/proc`, and it takes its name on the bus after its first call. */
    @Test
    fun keePassXcIsKnownByItsBusName() {
        create { m, s, b -> keys(m, s, b) }
        val live = keeper.sessions.next()
        assertNull(live.program)
        bus.names["org.keepassxc.KeePassXC.MainWindow"] = ":1.7"
        keys("ListShortcuts", "oa{sv}", session, token("l"))
        assertNull(live.program)
        bus.names["org.keepassxc.KeePassXC.MainWindow"] = ":1.9"
        keys("ListShortcuts", "oa{sv}", session, token("l"))
        assertEquals("keepassxc", live.program)
    }

    @Test
    fun keePassXcAsksOnlyWithItsButton() {
        bus.names["org.keepassxc.KeePassXC.MainWindow"] = ":1.9"
        create { m, s, b -> keys(m, s, b) }
        // Its start, once the button was pressed at some time.
        keys("ListShortcuts", "oa{sv}", session, token("l"))
        val none = 0L to mapOf("shortcuts" to Variant("a(sa{sv})", emptyList<Any>()))
        assertEquals(none, response("l"))
        keys("BindShortcuts", "oa(sa{sv})sa{sv}", session, wanted, "", token("b"))
        assertEquals(none, response("b"))
        assertEquals(0, keeper.asked.size)
        // The button.
        assertEquals(DBusMessage.METHOD_RETURN, keys("ConfigureShortcuts", "osa{sv}", session, "", token("x")).type)
        assertEquals(listOf(WantedShortcut("autotype", "Trigger global Auto-Type", "")), keeper.asked.next().first)
    }

    @Test
    fun couldNotBeAsked() {
        create { m, s, b -> keys(m, s, b) }
        keys("BindShortcuts", "oa(sa{sv})sa{sv}", session, wanted, "", token("b"))
        keeper.asked.next().second(null)
        assertEquals(2L, response("b").first)
    }

    @Test
    fun pressedAndChanged() {
        create { m, s, b -> keys(m, s, b) }
        val live = keeper.sessions.next()
        live.activated("autotype", 77)
        val down = bus.nextSignal()
        assertEquals(listOf("Activated", SettingsPortal.PATH, ":1.9"), listOf(down.member, down.path, down.destination))
        assertEquals(listOf(session, "autotype", 77L, emptyMap<String, Variant>()), down.body)
        live.deactivated("autotype", 78)
        assertEquals("Deactivated", bus.nextSignal().member)
        live.changed(listOf(PortalShortcut("autotype", "Trigger", null)))
        val changed = bus.nextSignal()
        assertEquals("oa(sa{sv})", changed.signature)
        assertEquals(listOf(session, listOf(listOf("autotype", told("Trigger", "")))), changed.body)
    }

    @Test
    fun sessionsAreTheCallersOwn() {
        create { m, s, b -> keys(m, s, b) }
        assertEquals(DBusMessage.ERROR, keys("ListShortcuts", "oa{sv}", session, token("l"), sender = ":1.7").type)
        fun close(sender: String) = bus.call("Close", sender = sender, path = session, iface = "org.freedesktop.portal.Session")
        assertEquals("org.freedesktop.DBus.Error.UnknownObject", close(":1.7").errorName)
        assertEquals(DBusMessage.METHOD_RETURN, close(":1.9").type)
        assertEquals(keeper.sessions.next(), keeper.gone.next())
    }

    private fun startTyping() {
        create { m, s, b -> remote(m, s, b) }
        remote("SelectDevices", "oa{sv}", session, token("d") + ("types" to Variant("u", 1L)) + ("persist_mode" to Variant("u", 1L)))
        assertEquals(0L, response("d").first)
        assertEquals("org.freedesktop.portal.Error.NotAllowed",
            remote("NotifyKeyboardKeysym", "oa{sv}iu", session, emptyMap<String, Variant>(), 65, 1L).errorName)
        remote("Start", "osa{sv}", session, "", token("s"))
    }

    @Test
    fun typing() {
        startTyping()
        typer.asked.next()(true)
        val (code, results) = response("s")
        assertEquals(0L, code)
        assertEquals(Variant("u", 1L), results["devices"])
        // The answer to a key comes once it is typed.
        val serial = bus.send(DBusMessage(DBusMessage.METHOD_CALL, SettingsPortal.PATH, RemoteDesktopPortal.IFACE, "NotifyKeyboardKeysym",
            "oa{sv}iu", listOf(session, emptyMap<String, Variant>(), 0x20ac, 1L), destination = SettingsPortal.NAME, sender = ":1.9"))
        val (key, pressed, done) = typer.keys.next()
        assertEquals(KeyTyper.Key.Symbol(0x20ac) to true, key to pressed)
        assertTrue(bus.received.isEmpty())
        done("no such key")
        val answer = bus.received.next()
        assertEquals(serial to "org.freedesktop.portal.Error.Failed", answer.replySerial to answer.errorName)
        assertEquals(listOf("no such key"), answer.body)
        bus.call("Close", path = session, iface = "org.freedesktop.portal.Session")
        assertEquals(4242, typer.gone.next())
        assertEquals(DBusMessage.ERROR, remote("NotifyKeyboardKeysym", "oa{sv}iu", session, emptyMap<String, Variant>(), 65, 1L).type)
    }

    @Test
    fun typingRefused() {
        startTyping()
        typer.asked.next()(false)
        assertEquals(1L, response("s").first)
        assertEquals("org.freedesktop.portal.Error.NotAllowed",
            remote("NotifyKeyboardKeysym", "oa{sv}iu", session, emptyMap<String, Variant>(), 65, 1L).errorName)
    }
}
