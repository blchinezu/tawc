package me.phie.tawc.notify

import me.phie.tawc.compositor.OpenWindow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** [MediaPlayers] against a [FakeBus]; the test is the programs that play. */
class MediaPlayersTest {
    private val shown = LinkedBlockingQueue<LinuxPlayer>()
    private val gone = LinkedBlockingQueue<String>()
    private val woken = LinkedBlockingQueue<Int>()
    /** Commands the players got: owner, member, arguments. */
    private val commands = LinkedBlockingQueue<Triple<String?, String?, List<Any?>>>()
    /** What a player answers, by its unique name; missing: an error. */
    private val state = java.util.concurrent.ConcurrentHashMap<String, Map<String, Variant>>()

    private lateinit var bus: FakeBus
    private lateinit var conn: DBusConnection
    private lateinit var players: MediaPlayers
    private var clock = 1000L

    @Before
    fun setUp() {
        bus = FakeBus()
        val socket = bus.connectClient()
        bus.serve()
        conn = DBusConnection.open(
            socket.getInputStream(), socket.getOutputStream(), { socket.close() }, uids = listOf(0L), name = "test",
        )
        players = MediaPlayers(conn, object : MediaPlayers.Sink {
            override fun show(player: LinuxPlayer, from: MediaPlayers) {
                shown.offer(player)
            }
            override fun gone(owner: String) {
                gone.offer(owner)
            }
        }, { clock }, { woken.offer(it) })
        conn.handler = players::onSignal
        thread(isDaemon = true) {
            while (true) answer(bus.received.take())
        }
    }

    @After
    fun tearDown() {
        players.close()
        conn.close()
        bus.close()
    }

    private fun answer(call: DBusMessage) {
        val props = state[call.destination]
        val body: Pair<String, List<Any?>>? = when {
            call.member == "GetAll" && call.body[0] == MediaPlayers.ROOT ->
                "a{sv}" to listOf(mapOf("Identity" to Variant("s", "Zen"), "DesktopEntry" to Variant("s", "zen")))
            call.member == "GetAll" -> props?.let { "a{sv}" to listOf(it) }
            call.member == "Get" -> props?.get(call.body[1])?.let { "v" to listOf(it) }
            else -> {
                commands.offer(Triple(call.destination, call.member, call.body))
                "" to emptyList()
            }
        }
        val reply = if (body == null) {
            DBusMessage(DBusMessage.ERROR, errorName = "org.freedesktop.DBus.Error.Failed", signature = "s",
                body = listOf("no"), replySerial = call.serial, destination = ":1.1", sender = call.destination)
        } else {
            DBusMessage(DBusMessage.METHOD_RETURN, signature = body.first, body = body.second,
                replySerial = call.serial, destination = ":1.1", sender = call.destination)
        }
        bus.send(reply)
    }

    private fun plays(owner: String, status: String, title: String = "A film", vararg more: Pair<String, Variant>) {
        state[owner] = mapOf(
            "PlaybackStatus" to Variant("s", status),
            "Rate" to Variant("d", 1.0),
            "Position" to Variant("x", 61_500_000L),
            "CanGoNext" to Variant("b", true),
            "CanGoPrevious" to Variant("b", false),
            "CanSeek" to Variant("b", true),
            "Metadata" to Variant("a{sv}", mapOf(
                "mpris:trackid" to Variant("o", "/org/mpris/MediaPlayer2/firefox"),
                "xesam:title" to Variant("s", title),
                "xesam:artist" to Variant("as", listOf("One", "", "Two")),
                "xesam:album" to Variant("s", "Album"),
                "mpris:artUrl" to Variant("s", "file:///home/u/.zen/firefox-mpris/1_2.png"),
                "mpris:length" to Variant("x", 125_000_000L),
            )),
            *more,
        )
    }

    private fun appears(name: String, owner: String) {
        bus.names[name] = owner
        ownerChanged(name, "", owner)
    }

    private fun ownerChanged(name: String, old: String, new: String) {
        bus.send(DBusMessage(DBusMessage.SIGNAL, DBusConnection.BUS_PATH, DBusConnection.BUS, "NameOwnerChanged", "sss",
            listOf(name, old, new), sender = DBusConnection.BUS))
    }

    private fun changed(owner: String, member: String = "PropertiesChanged") {
        if (member == "Seeked") {
            bus.send(DBusMessage(DBusMessage.SIGNAL, MediaPlayers.PATH, MediaPlayers.PLAYER, member, "x", listOf(5L), sender = owner))
        } else {
            bus.send(DBusMessage(DBusMessage.SIGNAL, MediaPlayers.PATH, "org.freedesktop.DBus.Properties", member, "sa{sv}as",
                listOf(MediaPlayers.PLAYER, emptyMap<String, Variant>(), emptyList<String>()), sender = owner))
        }
    }

    private fun <T> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: error("nothing came")
    private fun <T> LinkedBlockingQueue<T>.nothing() = assertNull(poll(300, TimeUnit.MILLISECONDS))

    @Test
    fun `a file without a title goes by its name`() {
        for ((url, title) in listOf("file:///home/u/My%20film%20%28a+b%29.mkv" to "My film (a+b).mkv", "https://example.org/x" to "")) {
            plays(":1.20", "Playing")
            state[":1.20"] = state.getValue(":1.20") + ("Metadata" to Variant("a{sv}", mapOf("xesam:url" to Variant("s", url))))
            if (title.isNotEmpty()) {
                bus.names["org.mpris.MediaPlayer2.vlc"] = ":1.20"
                players.start()
            } else {
                changed(":1.20")
            }
            assertEquals(title, shown.next().title)
        }
    }

    @Test
    fun `a player that runs already is shown with all it says`() {
        plays(":1.20", "Playing")
        bus.names["org.mpris.MediaPlayer2.firefox.instance_1_2"] = ":1.20"
        bus.names["org.mpris.MediaPlayer2.playerctld"] = ":1.21"
        bus.names["org.freedesktop.Other"] = ":1.22"
        players.start()
        assertEquals(
            LinuxPlayer(
                owner = ":1.20", pid = 4242, identity = "Zen", desktopEntry = "zen", playing = true,
                title = "A film", artist = "One, Two", album = "Album",
                art = "file:///home/u/.zen/firefox-mpris/1_2.png", track = "/org/mpris/MediaPlayer2/firefox",
                lengthMs = 125_000, positionMs = 61_500, positionAtMs = 1000, rate = 1.0,
                canPlay = true, canPause = true, canNext = true, canPrevious = false, canSeek = true,
            ),
            shown.next(),
        )
        shown.nothing()
    }

    @Test
    fun `a player in the list that is announced as well stays`() {
        plays(":1.20", "Playing")
        bus.names["org.mpris.MediaPlayer2.vlc"] = ":1.20"
        players.start()
        shown.next()
        ownerChanged("org.mpris.MediaPlayer2.vlc", "", ":1.20")
        gone.nothing()
        shown.nothing()
    }

    @Test
    fun `it is shown from its first playing until it stops`() {
        players.start()
        plays(":1.20", "Paused")
        appears("org.mpris.MediaPlayer2.vlc", ":1.20")
        shown.nothing()
        plays(":1.20", "Playing")
        changed(":1.20")
        assertTrue(shown.next().playing)
        plays(":1.20", "Paused")
        changed(":1.20")
        assertFalse(shown.next().playing)
        plays(":1.20", "Stopped")
        changed(":1.20")
        assertEquals(":1.20", gone.next())
        changed(":1.20")
        plays(":1.20", "Playing", title = "Next")
        changed(":1.20")
        assertEquals("Next", shown.next().title)
        ownerChanged("org.mpris.MediaPlayer2.vlc", ":1.20", "")
        assertEquals(":1.20", gone.next())
    }

    @Test
    fun `several signals for one change are read once`() {
        players.start()
        plays(":1.20", "Playing")
        appears("org.mpris.MediaPlayer2.vlc", ":1.20")
        // VLC takes a second name; it stays one player.
        appears("org.mpris.MediaPlayer2.vlc.instance7", ":1.20")
        shown.next()
        repeat(5) { changed(":1.20", if (it == 2) "Seeked" else "PropertiesChanged") }
        shown.next()
        shown.nothing()
        ownerChanged("org.mpris.MediaPlayer2.vlc.instance7", ":1.20", "")
        gone.nothing()
    }

    @Test
    fun `commands reach the player and wake its program first`() {
        players.start()
        plays(":1.20", "Playing")
        appears("org.mpris.MediaPlayer2.vlc", ":1.20")
        shown.next()
        woken.clear()
        players.pause(":1.20")
        assertEquals(Triple(":1.20", "Pause", emptyList<Any?>()), commands.next())
        assertEquals(4242, woken.next())
        shown.next()
        players.seekTo(":1.20", 90_000)
        assertEquals(Triple(":1.20", "SetPosition", listOf("/org/mpris/MediaPlayer2/firefox", 90_000_000L)), commands.next())
        shown.next()
        players.next(":1.99")
        commands.nothing()
    }

    @Test
    fun `a player without tracks is moved by the distance`() {
        players.start()
        plays(":1.20", "Playing", "", "Metadata" to Variant("a{sv}", emptyMap<String, Variant>()))
        appears("org.mpris.MediaPlayer2.odd", ":1.20")
        assertEquals("", shown.next().title)
        players.seekTo(":1.20", 60_000)
        assertEquals(Triple(":1.20", "Seek", listOf(-1_500_000L)), commands.next())
    }

    @Test
    fun `a dismissed player comes back when it plays`() {
        players.start()
        plays(":1.20", "Playing")
        appears("org.mpris.MediaPlayer2.vlc", ":1.20")
        shown.next()
        plays(":1.20", "Paused")
        changed(":1.20")
        shown.next()
        players.dismiss(":1.20")
        assertEquals(":1.20", gone.next())
        changed(":1.20")
        shown.nothing()
        plays(":1.20", "Playing")
        changed(":1.20")
        assertTrue(shown.next().playing)
    }

    @Test
    fun `a broken player doesn't stop the others, and an end takes all`() {
        plays(":1.20", "Playing")
        bus.names["org.mpris.MediaPlayer2.a"] = ":1.19"
        bus.names["org.mpris.MediaPlayer2.b"] = ":1.20"
        players.start()
        assertEquals(":1.20", shown.next().owner)
        players.close()
        assertEquals(":1.20", gone.next())
    }

    @Test
    fun `a tap picks the window that plays`() {
        fun window(id: String, title: String, focused: Long, pid: Int = 7) =
            OpenWindow(id, title, "zen", "zen", "Zen", "", "test", false, false, focused, pid)
        val windows = listOf(
            window("a", "A film - YouTube", 10), window("b", "News", 30), window("c", "A film", 40, pid = 8),
        )
        assertEquals("a", LinuxMedia.windowOf(windows, 7, "A film")?.activityId)
        assertEquals("b", LinuxMedia.windowOf(windows, 7, "Other")?.activityId)
        assertEquals("b", LinuxMedia.windowOf(windows, 7, "")?.activityId)
        assertNull(LinuxMedia.windowOf(windows, 9, "A film"))
        assertNull(LinuxMedia.windowOf(windows, 0, "A film"))
    }
}
