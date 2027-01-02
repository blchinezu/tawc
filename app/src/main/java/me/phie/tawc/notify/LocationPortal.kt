package me.phie.tawc.notify

/** Where the phone is, as Android says. Null: it doesn't know. */
internal data class Fix(
    val latitude: Double,
    val longitude: Double,
    /** In metres. */
    val accuracy: Double?,
    val altitude: Double?,
    /** In metres per second. */
    val speed: Double?,
    /** In degrees from north. */
    val heading: Double?,
    val timeMs: Long,
)

/** Who may know where the phone is, and how it is found out (me.phie.tawc.location.PhoneLocation). Any thread. */
internal interface Locator {
    /** A program that wants to know. */
    interface Session {
        val pid: Int
        /** [PortalCalls.programOf]; null: not known. */
        val program: String?
        /** As exact as can be; otherwise a rough place will do. */
        val exact: Boolean

        fun moved(fix: Fix)

        /** It may not know any longer. */
        fun ended()
    }

    /** May [session]'s program know? [answer] runs once: yes, no, or null if there is nothing to tell. */
    fun ask(session: Session, answer: (Boolean?) -> Unit)

    /** Tell [session] from now on, after a yes, until [closed]. */
    fun start(session: Session)

    /** Also of one that never started. */
    fun closed(session: Session)
}

/**
 * The XDG desktop portal's Location interface, version 1: how a browser
 * finds out where the phone is when a website asks (notes/location.md).
 *
 * [SettingsPortal] hands calls for this interface to [call], and calls on
 * its sessions and requests to [onObject].
 */
internal class LocationPortal(private val conn: DBusConnection, private val locator: Locator) {
    private val calls = PortalCalls(conn)

    private inner class Session(
        val path: String,
        val sender: String,
        override val pid: Int,
        override val program: String?,
        override val exact: Boolean,
    ) : Locator.Session {
        /** The question to the user, while it stands. */
        @Volatile var request: String? = null
        @Volatile var asked = false
        /** Guarded by this. */
        var closed = false

        override fun moved(fix: Fix) {
            if (sessions[path] !== this) return
            runCatching { conn.signal(SettingsPortal.PATH, IFACE, "LocationUpdated", "oa{sv}", listOf(path, told(fix)), sender) }
        }

        override fun ended() {
            if (close(this)) calls.closed(sender, path)
        }
    }

    /** By object path. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    val properties: Map<String, Variant> = mapOf("version" to Variant("u", VERSION))

    fun call(msg: DBusMessage) {
        when (msg.member) {
            "CreateSession" -> createSession(msg)
            "Start" -> start(msg)
            else -> conn.error(msg, PortalCalls.ERR_UNKNOWN_METHOD, "no method $IFACE.${msg.member}")
        }
    }

    /** A call on a path below the portal's; false if it isn't one of ours. */
    fun onObject(msg: DBusMessage): Boolean {
        val path = msg.path ?: return false
        val session = sessions.values.firstOrNull { (it.path == path || it.request == path) && it.sender == msg.sender } ?: return false
        calls.onObject(msg) { if (session.path == path) close(session) else session.request = null }
        return true
    }

    /** Bus client [name] is gone: so are its sessions. */
    fun senderGone(name: String) = sessions.values.filter { it.sender == name }.forEach { close(it) }

    /** The bus connection is gone. */
    fun closeAll() = sessions.values.toList().forEach { close(it) }

    /** False if it was closed already. */
    private fun close(session: Session): Boolean {
        synchronized(session) {
            if (session.closed) return false
            session.closed = true
        }
        sessions.remove(session.path, session)
        locator.closed(session)
        return true
    }

    /** Unlike those of the other portals it answers with the session itself, without a request. */
    private fun createSession(msg: DBusMessage) {
        if (msg.signature != "a{sv}") throw DBusException("CreateSession takes a{sv}")
        val sender = calls.sender(msg)
        val options = calls.options(msg.body[0])
        val path = calls.session(sender, options)
        val pid = calls.pidOf(sender)
        val exact = (options["accuracy"] as? Long ?: EXACT) >= STREET
        // Firefox always takes the same name.
        sessions.put(path, Session(path, sender, pid, calls.programOf(sender, pid), exact))?.let(::close)
        conn.reply(msg, "o", listOf(path))
    }

    private fun start(msg: DBusMessage) {
        if (msg.signature != "osa{sv}") throw DBusException("Start takes osa{sv}")
        val session = sessions[msg.body[0]]?.takeIf { it.sender == msg.sender } ?: throw DBusException("no session ${msg.body[0]}")
        if (session.asked) throw DBusException("the session is already started")
        val request = calls.request(session.sender, calls.options(msg.body[2]))
        session.asked = true
        session.request = request
        conn.reply(msg, "o", listOf(request))
        locator.ask(session) { answer ->
            synchronized(session) {
                // Given up meanwhile; the answer counts the next time.
                if (session.closed || session.request != request) return@ask
                session.request = null
                calls.respond(
                    session.sender, request,
                    when (answer) {
                        true -> PortalCalls.SUCCESS
                        false -> PortalCalls.CANCELLED
                        null -> PortalCalls.OTHER
                    },
                )
                if (answer == true) locator.start(session)
            }
        }
    }

    private fun told(fix: Fix): Map<String, Variant> = buildMap {
        put("Latitude", Variant("d", fix.latitude))
        put("Longitude", Variant("d", fix.longitude))
        fix.accuracy?.let { put("Accuracy", Variant("d", it)) }
        fix.altitude?.let { put("Altitude", Variant("d", it)) }
        fix.speed?.let { put("Speed", Variant("d", it)) }
        fix.heading?.let { put("Heading", Variant("d", it)) }
        put("Timestamp", Variant("(tt)", listOf(fix.timeMs / 1000, fix.timeMs % 1000 * 1000)))
    }

    companion object {
        const val IFACE = "org.freedesktop.portal.Location"
        private const val VERSION = 1L
        /** Values of `accuracy`; without one it is [EXACT]. */
        private const val STREET = 4L
        private const val EXACT = 5L

        val INTROSPECTION = """
              <interface name="$IFACE">
                <method name="CreateSession"><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="Start"><arg type="o" name="session_handle" direction="in"/><arg type="s" name="parent_window" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <signal name="LocationUpdated"><arg type="o" name="session_handle"/><arg type="a{sv}" name="location"/></signal>
                <property name="version" type="u" access="read"/>
              </interface>
        """.trim('\n').trimEnd()
    }
}
