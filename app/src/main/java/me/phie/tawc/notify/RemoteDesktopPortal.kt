package me.phie.tawc.notify

/** What the user allows a program to type, and where it goes (me.phie.tawc.shortcuts.Typing). Any thread. */
internal interface KeyTyper {
    /** A program that wants to type. */
    interface Session {
        val pid: Int
        /** [PortalCalls.programOf]; null: not known, or not yet. */
        val program: String?
    }

    sealed interface Key {
        /** An X11 keysym: what the key gives, as `A` or `Return`. */
        data class Symbol(val keysym: Int) : Key
        /** The key at a place, by its Linux number. */
        data class Code(val evdev: Int) : Key
    }

    /** May [session]'s program type? [answer] runs once: yes, no, or null if the user couldn't be asked. */
    fun ask(session: Session, answer: (Boolean?) -> Unit)

    /** One side of a key, in the order of the calls. [done] runs once, with null, or with why it can't be typed. */
    fun key(session: Session, key: Key, pressed: Boolean, done: (String?) -> Unit)

    fun closed(session: Session)
}

/**
 * The XDG desktop portal's RemoteDesktop interface, the keyboard only: how
 * a program types into other windows on Wayland, as KeePassXC's Auto-Type
 * does (notes/shortcuts.md). Version 1, without `ConnectToEIS`.
 *
 * [SettingsPortal] hands calls for this interface to [call], and calls on
 * its sessions and requests to [onObject].
 */
internal class RemoteDesktopPortal(
    private val conn: DBusConnection,
    private val typer: KeyTyper,
) {
    private val calls = PortalCalls(conn)

    private class Session(val path: String, val sender: String, override val pid: Int, @Volatile override var program: String?) : KeyTyper.Session {
        /** The question to the user, while it stands. */
        @Volatile var request: String? = null
        @Volatile var asked = false
        @Volatile var allowed = false
    }

    /** By object path. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    val properties: Map<String, Variant> = mapOf(
        "version" to Variant("u", VERSION),
        "AvailableDeviceTypes" to Variant("u", KEYBOARD),
    )

    fun call(msg: DBusMessage) {
        when (msg.member) {
            "CreateSession" -> createSession(msg)
            "SelectDevices" -> selectDevices(msg)
            "Start" -> start(msg)
            "NotifyKeyboardKeysym" -> key(msg) { KeyTyper.Key.Symbol(it) }
            "NotifyKeyboardKeycode" -> key(msg) { KeyTyper.Key.Code(it) }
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
    fun senderGone(name: String) = sessions.values.filter { it.sender == name }.forEach(::close)

    /** The bus connection is gone. */
    fun closeAll() = sessions.values.toList().forEach(::close)

    private fun close(session: Session) {
        session.allowed = false
        if (sessions.remove(session.path) != null) typer.closed(session)
    }

    private fun createSession(msg: DBusMessage) {
        if (msg.signature != "a{sv}") throw DBusException("CreateSession takes a{sv}")
        val sender = calls.sender(msg)
        val options = calls.options(msg.body[0])
        val path = calls.session(sender, options)
        val request = calls.request(sender, options)
        val pid = calls.pidOf(sender)
        val session = Session(path, sender, pid, calls.programOf(sender, pid))
        if (sessions.putIfAbsent(path, session) != null) throw DBusException("the session exists")
        conn.reply(msg, "o", listOf(request))
        calls.respond(sender, request, PortalCalls.SUCCESS, mapOf("session_handle" to Variant("s", path)))
    }

    private fun selectDevices(msg: DBusMessage) {
        if (msg.signature != "oa{sv}") throw DBusException("SelectDevices takes oa{sv}")
        val session = session(msg)
        val options = calls.options(msg.body[1])
        val request = calls.request(session.sender, options)
        val types = options["types"] as? Long ?: KEYBOARD
        if (types and KEYBOARD == 0L) throw DBusException("only a keyboard is available")
        conn.reply(msg, "o", listOf(request))
        calls.respond(session.sender, request, PortalCalls.SUCCESS)
    }

    private fun start(msg: DBusMessage) {
        if (msg.signature != "osa{sv}") throw DBusException("Start takes osa{sv}")
        val session = session(msg)
        if (session.asked) throw DBusException("the session is already started")
        val request = calls.request(session.sender, calls.options(msg.body[2]))
        session.asked = true
        session.request = request
        conn.reply(msg, "o", listOf(request))
        typer.ask(session) { answer ->
            // Given up meanwhile; the answer counts the next time.
            if (sessions[session.path] !== session || session.request != request) return@ask
            session.request = null
            session.allowed = answer == true
            when (answer) {
                true -> calls.respond(
                    session.sender, request, PortalCalls.SUCCESS,
                    mapOf("devices" to Variant("u", KEYBOARD), "clipboard_enabled" to Variant("b", false)),
                )
                false -> calls.respond(session.sender, request, PortalCalls.CANCELLED)
                null -> calls.respond(session.sender, request, PortalCalls.OTHER)
            }
        }
    }

    private fun key(msg: DBusMessage, key: (Int) -> KeyTyper.Key) {
        if (msg.signature != "oa{sv}iu") throw DBusException("${msg.member} takes oa{sv}iu")
        val session = session(msg)
        if (!session.allowed) return conn.error(msg, ERR_NOT_ALLOWED, "the session isn't started")
        typer.key(session, key((msg.body[2] as Number).toInt()), pressed = (msg.body[3] as Number).toLong() != 0L) { why ->
            runCatching { if (why == null) conn.reply(msg) else conn.error(msg, PortalCalls.ERR_FAILED, why) }
        }
    }

    private fun session(msg: DBusMessage): Session {
        val session = sessions[msg.body[0]]?.takeIf { it.sender == msg.sender } ?: throw DBusException("no session ${msg.body[0]}")
        if (session.program == null) session.program = calls.programOf(session.sender, session.pid)
        return session
    }

    companion object {
        const val IFACE = "org.freedesktop.portal.RemoteDesktop"
        private const val VERSION = 1L
        private const val KEYBOARD = 1L
        private const val ERR_NOT_ALLOWED = "org.freedesktop.portal.Error.NotAllowed"

        val INTROSPECTION = """
              <interface name="$IFACE">
                <method name="CreateSession"><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="SelectDevices"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="Start"><arg type="o" name="session_handle" direction="in"/><arg type="s" name="parent_window" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="NotifyKeyboardKeycode"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="i" name="keycode" direction="in"/><arg type="u" name="state" direction="in"/></method>
                <method name="NotifyKeyboardKeysym"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="i" name="keysym" direction="in"/><arg type="u" name="state" direction="in"/></method>
                <property name="AvailableDeviceTypes" type="u" access="read"/>
                <property name="version" type="u" access="read"/>
              </interface>
        """.trim('\n').trimEnd()
    }
}
