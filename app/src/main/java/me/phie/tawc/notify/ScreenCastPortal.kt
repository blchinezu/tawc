package me.phie.tawc.notify

import java.io.FileDescriptor
import java.util.UUID

/** What the user shares, as the portal tells the app. */
internal interface ScreenShare {
    /** [ScreenCastPortal.SOURCE_SCREEN] or [ScreenCastPortal.SOURCE_WINDOW]. */
    val sourceType: Long
    /** PipeWire node id of the stream. */
    val node: Long
    val width: Int
    val height: Int
    /** Names what is shared, for [ScreenShareSource.ask]. */
    val key: String

    /** A new connection to the distro's PipeWire, where the stream is.
     *  The caller closes it. Throws if there is none. */
    fun openPipeWire(): Remote

    /** End it. Safe to repeat. [mayResume]: the app may ask for [key]
     *  again right away, with a restore token. */
    fun stop(mayResume: Boolean = false)

    class Remote(val fd: FileDescriptor, val close: () -> Unit)
}

/** Where [ScreenCastPortal] gets its shares from (me.phie.tawc.share.ScreenShares). */
internal interface ScreenShareSource {
    interface Pending {
        /** The app gave up: close the picker. */
        fun cancel()
    }

    sealed class Answer {
        class Shared(val share: ScreenShare) : Answer()
        object Cancelled : Answer()
        object Failed : Answer()
    }

    /**
     * Let the user pick something of [types] (`SOURCE_` bits) for process
     * [pid] (0: unknown), or, if it is still there, share [key], which
     * they just picked. Calls [answer] once and, after [Answer.Shared],
     * [ended] once when the share is over however that came about. Any
     * thread.
     */
    fun ask(pid: Int, types: Long, key: String?, answer: (Answer) -> Unit, ended: () -> Unit): Pending
}

/**
 * The XDG desktop portal's ScreenCast interface: how Linux apps share a
 * window or screen on Wayland (notes/screen-sharing.md). TAWC offers its
 * windows and the Android screen; which one is the user's choice, every
 * time. The one exception is an app that shares what was just picked once more ([Grant]).
 *
 * [SettingsPortal] owns the portal's name and object and hands calls for
 * this interface to [call], and calls on its sessions and requests to
 * [onObject].
 */
internal class ScreenCastPortal(
    private val conn: DBusConnection,
    private val source: ScreenShareSource,
    private val graceMs: Long = GRACE_MS,
) {
    private class Session(val sender: String) {
        var sourcesSelected = false
        /** The app wants a restore token. */
        var persist = false
        /** What the app wants to share, `SOURCE_` bits. */
        var types = SOURCE_SCREEN or SOURCE_WINDOW
        /** What a restore token stood for. */
        var key: String? = null
        var started = false
        var pending: ScreenShareSource.Pending? = null
        var request: String? = null
        var share: ScreenShare? = null
    }

    /**
     * A restore token: lets the app that got it share [key] again
     * without asking. Chromium needs that, since it asks once for the
     * preview in its own dialog and again for the share itself. Good for
     * one use by the same bus client, while the first share lasts and
     * [graceMs] after.
     */
    private class Grant(val sender: String, val key: String, val session: String, var expiresNs: Long? = null)

    private val lock = Any()
    private val grants = HashMap<String, Grant>()
    /** By object path. */
    private val sessions = HashMap<String, Session>()
    private var counter = 0

    val properties: Map<String, Variant> = mapOf(
        "version" to Variant("u", VERSION),
        "AvailableSourceTypes" to Variant("u", SOURCE_SCREEN or SOURCE_WINDOW),
        "AvailableCursorModes" to Variant("u", CURSOR_HIDDEN),
    )

    fun call(msg: DBusMessage) {
        when (msg.member) {
            "CreateSession" -> createSession(msg)
            "SelectSources" -> selectSources(msg)
            "Start" -> start(msg)
            "OpenPipeWireRemote" -> openPipeWireRemote(msg)
            else -> conn.error(msg, ERR_UNKNOWN_METHOD, "no method $IFACE.${msg.member}")
        }
    }

    /** A call on a path below the portal's; false if it isn't one of ours. */
    fun onObject(msg: DBusMessage): Boolean {
        val path = msg.path ?: return false
        if (!path.startsWith(SESSION_PATH) && !path.startsWith(REQUEST_PATH)) return false
        val isSession = path.startsWith(SESSION_PATH)
        val known = synchronized(lock) {
            if (isSession) sessions[path]?.sender == msg.sender
            else sessions.values.any { it.request == path && it.sender == msg.sender }
        }
        when {
            !known -> conn.error(msg, ERR_UNKNOWN_OBJECT, "no object $path")
            msg.member == "Close" && (msg.iface ?: SESSION) in setOf(SESSION, REQUEST) -> {
                if (isSession) close(path, tell = false) else cancelRequest(path)
                conn.reply(msg)
            }
            msg.iface == PROPERTIES && msg.member == "GetAll" ->
                conn.reply(msg, "a{sv}", listOf(if (isSession) mapOf("version" to Variant("u", 1L)) else emptyMap()))
            else -> conn.error(msg, ERR_UNKNOWN_METHOD, "no method ${msg.iface}.${msg.member}")
        }
        return true
    }

    /** Bus client [name] is gone: so are its sessions. */
    fun senderGone(name: String) {
        val paths = synchronized(lock) { sessions.filterValues { it.sender == name }.keys.toList() }
        synchronized(lock) { grants.values.removeAll { it.sender == name } }
        for (path in paths) close(path, tell = false)
    }

    /** The bus connection is gone. */
    fun closeAll() {
        val paths = synchronized(lock) {
            grants.clear()
            sessions.keys.toList()
        }
        for (path in paths) close(path, tell = false)
    }

    private fun createSession(msg: DBusMessage) {
        if (msg.signature != "a{sv}") throw DBusException("CreateSession takes a{sv}")
        val sender = sender(msg)
        val options = options(msg.body[0])
        val session = objectPath(SESSION_PATH, sender, options["session_handle_token"])
        val request = objectPath(REQUEST_PATH, sender, options["handle_token"])
        synchronized(lock) {
            if (session in sessions) throw DBusException("the session exists")
            sessions[session] = Session(sender)
        }
        conn.reply(msg, "o", listOf(request))
        respond(sender, request, SUCCESS, mapOf("session_handle" to Variant("s", session)))
    }

    private fun selectSources(msg: DBusMessage) {
        if (msg.signature != "oa{sv}") throw DBusException("SelectSources takes oa{sv}")
        val sender = sender(msg)
        val options = options(msg.body[1])
        val request = objectPath(REQUEST_PATH, sender, options["handle_token"])
        synchronized(lock) {
            val s = session(msg.body[0] as String, sender)
            if (s.sourcesSelected) throw DBusException("sources are already selected")
            s.sourcesSelected = true
            s.persist = (options["persist_mode"] as? Long ?: 0L) != 0L
            s.key = (options["restore_token"] as? String)?.let { redeem(it, sender) }
            (options["types"] as? Long)?.let { s.types = s.types and it }
            if (s.types == 0L) throw DBusException("no such source type")
        }
        conn.reply(msg, "o", listOf(request))
        respond(sender, request, SUCCESS, emptyMap())
    }

    private fun start(msg: DBusMessage) {
        if (msg.signature != "osa{sv}") throw DBusException("Start takes osa{sv}")
        val sender = sender(msg)
        val path = msg.body[0] as String
        val request = objectPath(REQUEST_PATH, sender, options(msg.body[2])["handle_token"])
        val session = synchronized(lock) {
            val s = session(path, sender)
            if (!s.sourcesSelected) throw DBusException("no sources selected")
            if (s.started) throw DBusException("the session is already started")
            s.started = true
            s.request = request
            s
        }
        conn.reply(msg, "o", listOf(request))
        val pid = runCatching {
            (conn.call(
                DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
                "GetConnectionUnixProcessID", "s", listOf(sender),
            )[0] as Long).toInt()
        }.getOrDefault(0)
        val pending = source.ask(
            pid,
            session.types,
            session.key,
            answer = { answered(path, session, request, it) },
            ended = { close(path, tell = true) },
        )
        val gone = synchronized(lock) {
            if (sessions[path] === session && session.request == request) session.pending = pending
            sessions[path] !== session
        }
        if (gone) pending.cancel()
    }

    private fun answered(path: String, session: Session, request: String, answer: ScreenShareSource.Answer) {
        val share = (answer as? ScreenShareSource.Answer.Shared)?.share
        val live = synchronized(lock) {
            val live = sessions[path] === session && session.request == request
            if (live) {
                session.pending = null
                session.request = null
                session.share = share
            }
            live
        }
        if (!live) {
            share?.stop()
            return
        }
        if (share == null) {
            val code = if (answer is ScreenShareSource.Answer.Cancelled) CANCELLED else OTHER
            respond(session.sender, request, code, emptyMap())
            return
        }
        val stream = listOf(
            share.node,
            mapOf(
                "source_type" to Variant("u", share.sourceType),
                "size" to Variant("(ii)", listOf(share.width, share.height)),
            ),
        )
        val results = linkedMapOf("streams" to Variant("a(ua{sv})", listOf(stream)))
        if (session.persist) {
            val token = UUID.randomUUID().toString()
            synchronized(lock) { grants[token] = Grant(session.sender, share.key, path) }
            results["restore_token"] = Variant("s", token)
            results["persist_mode"] = Variant("u", PERSIST_WHILE_RUNNING)
        }
        respond(session.sender, request, SUCCESS, results)
    }

    /** What [token] stands for, once. Call with [lock] held. */
    private fun redeem(token: String, sender: String): String? {
        val now = System.nanoTime()
        grants.values.removeAll { g -> g.expiresNs?.let { it - now < 0 } ?: false }
        if (grants[token]?.sender != sender) return null
        return grants.remove(token)?.key
    }

    private fun openPipeWireRemote(msg: DBusMessage) {
        if (msg.signature != "oa{sv}") throw DBusException("OpenPipeWireRemote takes oa{sv}")
        val share = synchronized(lock) { session(msg.body[0] as String, sender(msg)).share }
            ?: throw DBusException("nothing is shared")
        val remote = try {
            share.openPipeWire()
        } catch (e: Exception) {
            conn.error(msg, ERR_FAILED, "no connection to PipeWire: ${e.message}")
            return
        }
        try {
            conn.reply(msg, "h", listOf(0), fds = listOf(remote.fd))
        } finally {
            remote.close()
        }
    }

    /** End a session; [tell] its app when it didn't ask for it. */
    private fun close(path: String, tell: Boolean) {
        var mayResume = false
        val s = synchronized(lock) {
            val expires = System.nanoTime() + graceMs * 1_000_000
            for (g in grants.values) if (g.session == path && g.expiresNs == null) {
                g.expiresNs = expires
                mayResume = true
            }
            sessions.remove(path)
        } ?: return
        s.pending?.cancel()
        s.share?.stop(mayResume)
        if (tell) runCatching { conn.signal(path, SESSION, "Closed", "a{sv}", listOf(emptyMap<String, Variant>()), s.sender) }
    }

    private fun cancelRequest(request: String) {
        val pending = synchronized(lock) {
            val s = sessions.values.firstOrNull { it.request == request } ?: return
            s.request = null
            s.pending.also { s.pending = null }
        }
        pending?.cancel()
    }

    private fun respond(sender: String, request: String, code: Long, results: Map<String, Variant>) {
        runCatching { conn.signal(request, REQUEST, "Response", "ua{sv}", listOf(code, results), sender) }
    }

    /** Call with [lock] held. */
    private fun session(path: String, sender: String): Session =
        sessions[path]?.takeIf { it.sender == sender } ?: throw DBusException("no session $path")

    private fun sender(msg: DBusMessage): String = msg.sender ?: throw DBusException("no sender")

    private fun options(v: Any?): Map<String, Any?> =
        (v as Map<*, *>).entries.associate { (k, value) -> k as String to (value as Variant).value }

    /** `<base>/<sender>/<token>`, which apps work out for themselves. */
    private fun objectPath(base: String, sender: String, token: Any?): String {
        val t = token as? String ?: synchronized(lock) { "tawc${++counter}" }
        if (!TOKEN.matches(t)) throw DBusException("bad token")
        return base + sender.removePrefix(":").replace('.', '_') + "/" + t
    }

    companion object {
        const val IFACE = "org.freedesktop.portal.ScreenCast"
        private const val SESSION = "org.freedesktop.portal.Session"
        private const val REQUEST = "org.freedesktop.portal.Request"
        private const val SESSION_PATH = "${SettingsPortal.PATH}/session/"
        private const val REQUEST_PATH = "${SettingsPortal.PATH}/request/"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val ERR_UNKNOWN_METHOD = "org.freedesktop.DBus.Error.UnknownMethod"
        private const val ERR_UNKNOWN_OBJECT = "org.freedesktop.DBus.Error.UnknownObject"
        private const val ERR_FAILED = "org.freedesktop.portal.Error.Failed"

        private const val VERSION = 4L
        /** `persist_mode` 1: until the app quits, the longest TAWC gives. */
        private const val PERSIST_WHILE_RUNNING = 1L
        const val SOURCE_SCREEN = 1L
        const val SOURCE_WINDOW = 2L
        /** How long a restore token outlives its share. */
        const val GRACE_MS = 10_000L
        private const val CURSOR_HIDDEN = 1L
        private const val SUCCESS = 0L
        private const val CANCELLED = 1L
        private const val OTHER = 2L
        private val TOKEN = Regex("[A-Za-z0-9_]{1,255}")

        val INTROSPECTION = """
              <interface name="$IFACE">
                <method name="CreateSession"><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="SelectSources"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="Start"><arg type="o" name="session_handle" direction="in"/><arg type="s" name="parent_window" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="OpenPipeWireRemote"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="h" name="fd" direction="out"/></method>
                <property name="AvailableSourceTypes" type="u" access="read"/>
                <property name="AvailableCursorModes" type="u" access="read"/>
                <property name="version" type="u" access="read"/>
              </interface>
        """.trim('\n').trimEnd()
    }
}
