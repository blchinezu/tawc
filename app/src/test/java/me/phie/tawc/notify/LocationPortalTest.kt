package me.phie.tawc.notify

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** [LocationPortal], called as Firefox and Chromium do. */
class LocationPortalTest {
    private class Recorder : Locator {
        val asked = LinkedBlockingQueue<Pair<Locator.Session, (Boolean?) -> Unit>>()
        val started = LinkedBlockingQueue<Locator.Session>()
        val gone = LinkedBlockingQueue<Locator.Session>()
        override fun ask(session: Locator.Session, answer: (Boolean?) -> Unit) { asked += session to answer }
        override fun start(session: Locator.Session) { started += session }
        override fun closed(session: Locator.Session) { gone += session }
    }

    private val bus = FakeBus()
    private val locator = Recorder()
    private lateinit var conn: DBusConnection

    @Before
    fun connect() {
        bus.serve()
        val socket = bus.connectClient()
        conn = DBusConnection.open(socket.getInputStream(), socket.getOutputStream(), { socket.close() }, listOf(0L), "test")
        val portal = SettingsPortal(conn, location = LocationPortal(conn, locator)) { emptyMap() }
        conn.handler = { portal.handle(it) }
    }

    @After
    fun close() {
        conn.close()
        bus.close()
    }

    private val session = "${SettingsPortal.PATH}/session/1_9/firefox"
    private val fix = Fix(47.5, 19.25, accuracy = 12.0, altitude = null, speed = null, heading = 90.0, timeMs = 1_700_000_000_123)
    private fun request(token: String) = "${SettingsPortal.PATH}/request/1_9/$token"
    private fun call(member: String, sig: String, vararg body: Any?, sender: String = ":1.9", path: String = SettingsPortal.PATH, iface: String = LocationPortal.IFACE) =
        bus.call(member, sig, body.toList(), sender, path, iface)
    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: error("nothing came")

    private fun create(vararg options: Pair<String, Variant>) =
        assertEquals(listOf(session), call("CreateSession", "a{sv}", mapOf("session_handle_token" to Variant("s", "firefox"), *options)).body)

    private fun start(token: String) =
        assertEquals(listOf(request(token)), call("Start", "osa{sv}", session, "", mapOf("handle_token" to Variant("s", token))).body)

    private fun response(token: String): Long {
        val m = bus.nextSignal()
        assertEquals("Response", m.member)
        assertEquals(request(token), m.path)
        assertEquals(":1.9", m.destination)
        return m.body[0] as Long
    }

    @Test
    fun announced() = assertEquals(
        mapOf("version" to Variant("u", 1L)),
        call("GetAll", "s", LocationPortal.IFACE, iface = "org.freedesktop.DBus.Properties").body[0],
    )

    @Test
    fun tellsAfterAYes() {
        create()
        start("a")
        val (asked, answer) = locator.asked.next()
        assertEquals(4242, asked.pid)
        assertTrue(asked.exact)
        assertEquals(0, locator.started.size)
        answer(true)
        assertEquals(0L, response("a"))
        assertEquals(asked, locator.started.next())
        asked.moved(fix)
        val m = bus.nextSignal()
        assertEquals("LocationUpdated" to SettingsPortal.PATH, m.member to m.path)
        assertEquals(":1.9", m.destination)
        assertEquals(
            listOf(
                session,
                mapOf(
                    "Latitude" to Variant("d", 47.5), "Longitude" to Variant("d", 19.25), "Accuracy" to Variant("d", 12.0),
                    "Heading" to Variant("d", 90.0), "Timestamp" to Variant("(tt)", listOf(1_700_000_000L, 123_000L)),
                ),
            ),
            m.body,
        )
        assertEquals(DBusMessage.METHOD_RETURN, call("Close", "", path = session, iface = "org.freedesktop.portal.Session").type)
        assertEquals(asked, locator.gone.next())
        // Nothing goes to a session that is over.
        asked.moved(fix)
        create()
        start("b")
        locator.asked.next().second(false)
        assertEquals(1L, response("b"))
        assertEquals(0, locator.started.size)
    }

    @Test
    fun roughlyWillDo() {
        create("accuracy" to Variant("u", 2L))
        start("a")
        val (asked, answer) = locator.asked.next()
        assertFalse(asked.exact)
        answer(null)
        assertEquals(2L, response("a"))
    }

    /** Firefox opens the next one under the same name. */
    @Test
    fun aNewSessionTakesThePlaceOfTheOld() {
        create()
        start("a")
        val (old, answer) = locator.asked.next()
        create()
        assertEquals(old, locator.gone.next())
        answer(true)
        start("b")
        locator.asked.next().second(true)
        assertEquals(0L, response("b"))
        assertEquals(1, locator.started.size)
    }

    @Test
    fun takenBack() {
        create()
        start("a")
        val (asked, answer) = locator.asked.next()
        answer(true)
        assertEquals(0L, response("a"))
        asked.ended()
        val m = bus.nextSignal()
        assertEquals(Triple("Closed", session, ":1.9"), Triple(m.member, m.path, m.destination))
        assertEquals(asked, locator.gone.next())
        asked.ended()
        assertNull(locator.gone.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun othersCantUseASession() {
        create()
        assertEquals(DBusMessage.ERROR, call("Start", "osa{sv}", session, "", emptyMap<String, Variant>(), sender = ":1.8").type)
        assertEquals(DBusMessage.ERROR, call("Close", "", sender = ":1.8", path = session, iface = "org.freedesktop.portal.Session").type)
        assertEquals(0, locator.asked.size)
        assertEquals(0, locator.gone.size)
    }
}
