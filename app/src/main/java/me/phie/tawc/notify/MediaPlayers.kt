package me.phie.tawc.notify

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What a Linux program plays, as Android shows it. */
data class LinuxPlayer(
    /** The program's unique name on its bus. */
    val owner: String,
    val pid: Int,
    /** Its name for people, like "Mozilla Zen". */
    val identity: String,
    /** Its .desktop id, or empty. */
    val desktopEntry: String,
    val playing: Boolean,
    val title: String,
    val artist: String,
    val album: String,
    /** A `file://` URI in the distro, or empty. */
    val art: String,
    val track: String,
    /** 0 when unknown, or endless like a live stream. */
    val lengthMs: Long,
    val positionMs: Long,
    /** When it was there ([MediaPlayers.clock]). */
    val positionAtMs: Long,
    val rate: Double,
    val canPlay: Boolean,
    val canPause: Boolean,
    val canNext: Boolean,
    val canPrevious: Boolean,
    val canSeek: Boolean,
)

/**
 * The media players (MPRIS) on one distro's session bus, over the
 * connection [NotificationServer] owns, which hands its signals here
 * (notes/notifications.md "Media controls"). Any change a player signals
 * has everything read again: some properties, like the position, never
 * signal. Nothing is asked on a timer, as a call wakes a paused program.
 *
 * A player is shown from its first playing until it stops, or until the
 * user dismisses it. Calls to players run on a thread of their own: one
 * that hangs doesn't hold up the rest of the bus.
 */
class MediaPlayers(
    private val conn: DBusConnection,
    private val sink: Sink,
    private val clock: () -> Long,
    /** Let program `pid` run: it gets a call. */
    private val wake: (Int) -> Unit = {},
) {
    interface Sink {
        /** [player] is there or changed. */
        fun show(player: LinuxPlayer, from: MediaPlayers)

        /** The player [owner] stopped, was dismissed or is gone. */
        fun gone(owner: String)
    }

    private class Player(val owner: String) {
        val names = HashSet<String>()
        var pid = 0
        var identity = ""
        var desktopEntry = ""
        var shown = false
        var readSoon = false
        var track = ""
        var positionMs = 0L
    }

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tawc-media").apply { isDaemon = true }
    }

    // On the executor only.
    private val players = LinkedHashMap<String, Player>()

    fun start() = later {
        for (rule in listOf(
            "type='signal',path='$PATH',interface='$PROPERTIES',member='PropertiesChanged'",
            "type='signal',path='$PATH',interface='$PLAYER',member='Seeked'",
        )) {
            bus("AddMatch", rule)
        }
        for (name in bus("ListNames")[0] as List<*>) {
            if (isPlayer(name as String)) guarded { add(name, bus("GetNameOwner", name)[0] as String) }
        }
    }

    /** A signal arrived on the connection. */
    fun onSignal(msg: DBusMessage) {
        if (msg.member == "NameOwnerChanged" && msg.sender == DBusConnection.BUS) {
            val name = msg.body.getOrNull(0) as? String ?: return
            val new = msg.body.getOrNull(2) as? String ?: return
            if (isPlayer(name)) {
                later {
                    // The new one may be known from the list already.
                    players.values.filter { name in it.names && it.owner != new }.forEach { drop(it, name) }
                    if (new.isNotEmpty()) add(name, new)
                }
            }
        } else if (msg.path == PATH && (msg.member == "PropertiesChanged" || msg.member == "Seeked")) {
            val sender = msg.sender ?: return
            later { players[sender]?.let(::readSoon) }
        }
    }

    fun play(owner: String) = send(owner, "Play")
    fun pause(owner: String) = send(owner, "Pause")
    fun stop(owner: String) = send(owner, "Stop")
    fun next(owner: String) = send(owner, "Next")
    fun previous(owner: String) = send(owner, "Previous")
    fun raise(owner: String) = send(owner, "Raise", iface = ROOT)

    fun seekTo(owner: String, ms: Long) = later {
        val p = players[owner] ?: return@later
        // Some players name no track, and take only a distance.
        if (p.track.isEmpty()) {
            call(p, PLAYER, "Seek", "x", listOf((ms - position(p)) * 1000))
        } else {
            call(p, PLAYER, "SetPosition", "ox", listOf(p.track, ms * 1000))
        }
        readSoon(p)
    }

    /** The user swiped it away: only playing brings it back. */
    fun dismiss(owner: String) = later { players[owner]?.let(::hide) }

    /** The bus is gone, and all players with it. */
    fun close() {
        later { players.values.toList().forEach(::hide) }
        executor.shutdown()
    }

    private fun send(owner: String, member: String, iface: String = PLAYER) = later {
        val p = players[owner] ?: return@later
        call(p, iface, member)
        readSoon(p)
    }

    private fun add(name: String, owner: String) {
        val known = players[owner]
        val p = known ?: Player(owner).also { players[owner] = it }
        p.names += name
        if (known != null) return
        p.pid = (bus("GetConnectionUnixProcessID", owner)[0] as Long).toInt()
        read(p)
    }

    private fun drop(p: Player, name: String) {
        p.names -= name
        if (p.names.isNotEmpty()) return
        players.remove(p.owner)
        hide(p)
    }

    private fun hide(p: Player) {
        if (!p.shown) return
        p.shown = false
        sink.gone(p.owner)
    }

    /** A new track comes as several signals. */
    private fun readSoon(p: Player) {
        if (p.readSoon) return
        p.readSoon = true
        executor.schedule({
            p.readSoon = false
            if (players[p.owner] === p) guarded { read(p) }
        }, SETTLE_MS, TimeUnit.MILLISECONDS)
    }

    private fun read(p: Player) {
        val now = clock()
        val all = properties(p, PLAYER)
        val status = all["PlaybackStatus"]
        if (status == "Playing") p.shown = true
        if (status != "Playing" && status != "Paused") hide(p)
        if (!p.shown) return
        if (p.identity.isEmpty()) {
            val root = properties(p, ROOT)
            p.identity = root["Identity"] as? String ?: ""
            p.desktopEntry = (root["DesktopEntry"] as? String ?: "").removeSuffix(".desktop")
        }
        val meta = values(all["Metadata"])
        p.track = (meta["mpris:trackid"] as? String ?: "").takeIf { it.startsWith("/") && it != NO_TRACK } ?: ""
        p.positionMs = micros(all["Position"])
        // `CanControl` false: the player takes no commands at all.
        val can = all["CanControl"] != false
        sink.show(
            LinuxPlayer(
                owner = p.owner,
                pid = p.pid,
                identity = p.identity,
                desktopEntry = p.desktopEntry,
                playing = status == "Playing",
                title = text(meta["xesam:title"]).ifEmpty { fileName(meta["xesam:url"]) },
                artist = text(meta["xesam:artist"]),
                album = text(meta["xesam:album"]),
                art = text(meta["mpris:artUrl"]),
                track = p.track,
                lengthMs = micros(meta["mpris:length"]).takeIf { it < MAX_LENGTH_MS } ?: 0,
                positionMs = p.positionMs,
                positionAtMs = now,
                rate = (all["Rate"] as? Double)?.takeIf { it > 0 } ?: 1.0,
                canPlay = can && all["CanPlay"] != false,
                canPause = can && all["CanPause"] != false,
                canNext = can && all["CanGoNext"] == true,
                canPrevious = can && all["CanGoPrevious"] == true,
                canSeek = can && all["CanSeek"] == true,
            ),
            this,
        )
    }

    private fun position(p: Player): Long = micros(
        (call(p, PROPERTIES, "Get", "ss", listOf(PLAYER, "Position"))[0] as? Variant)?.value,
    )

    private fun micros(v: Any?): Long = ((v as? Number)?.toLong() ?: 0L).coerceAtLeast(0) / 1000

    /** Players mix up strings and lists of them. */
    private fun text(v: Any?): String = when (v) {
        is String -> v
        is List<*> -> v.filterIsInstance<String>().filter { it.isNotEmpty() }.joinToString(", ")
        else -> ""
    }

    /** VLC names no title for a file without one inside. */
    private fun fileName(url: Any?): String {
        val name = (url as? String)?.takeIf { it.startsWith("file://") }?.substringAfterLast('/') ?: return ""
        return runCatching { java.net.URLDecoder.decode(name.replace("+", "%2B"), "UTF-8") }.getOrDefault(name)
    }

    private fun properties(p: Player, iface: String) = values(call(p, PROPERTIES, "GetAll", "s", listOf(iface))[0])

    private fun values(dict: Any?): Map<String, Any?> =
        (dict as? Map<*, *> ?: emptyMap<Any?, Any?>()).entries.associate { (k, v) -> k.toString() to (v as? Variant)?.value }

    private fun call(p: Player, iface: String, member: String, signature: String = "", body: List<Any?> = emptyList()): List<Any?> {
        wake(p.pid)
        return conn.call(p.owner, PATH, iface, member, signature, body, CALL_TIMEOUT_MS)
    }

    private fun bus(member: String, vararg args: String): List<Any?> = conn.call(
        DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, member, "s".repeat(args.size), args.toList(),
    )

    private fun later(block: () -> Unit) {
        // Refused once the bus is gone.
        runCatching { executor.execute { guarded(block) } }
    }

    /** A player that ends in the middle, hangs or answers nonsense. */
    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: DBusException) {
            if (conn.isOpen) conn.onError?.invoke(e)
        } catch (e: java.io.IOException) {
            // The bus is gone; close() follows.
        } catch (e: RuntimeException) {
            conn.onError?.invoke(e)
        }
    }

    companion object {
        const val PATH = "/org/mpris/MediaPlayer2"
        const val ROOT = "org.mpris.MediaPlayer2"
        const val PLAYER = "org.mpris.MediaPlayer2.Player"
        private const val PREFIX = "org.mpris.MediaPlayer2."
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val NO_TRACK = "/org/mpris/MediaPlayer2/TrackList/NoTrack"
        private const val SETTLE_MS = 60L
        private const val CALL_TIMEOUT_MS = 3_000L
        private const val MAX_LENGTH_MS = 7L * 24 * 3600 * 1000

        /** playerctld only repeats the others. */
        private fun isPlayer(name: String) = name.startsWith(PREFIX) && name != PREFIX + "playerctld"
    }
}
