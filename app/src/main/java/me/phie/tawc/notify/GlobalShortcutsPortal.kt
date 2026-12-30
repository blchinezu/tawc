package me.phie.tawc.notify

import me.phie.tawc.keepass.KeePassXc

/** One of a program's shortcuts, as the portal tells it. */
internal data class PortalShortcut(
    /** The program's own name for it. */
    val id: String,
    /** What it does, in the program's words. */
    val about: String,
    /** The key combination for people to read; null: the user gave it none. */
    val trigger: String?,
)

/** A shortcut a program wants to have. */
internal data class WantedShortcut(
    val id: String,
    val about: String,
    /** The keys it proposes, in the portal's notation (`CTRL+ALT+a`), or "". */
    val preferred: String,
)

/** Who keeps and watches the key combinations (me.phie.tawc.shortcuts.GlobalShortcuts). Any thread. */
internal interface ShortcutKeeper {
    /** A session of a program, which can be told that its keys were pressed. */
    interface Session {
        val pid: Int
        /** [PortalCalls.programOf]; null: not known, or not yet. */
        val program: String?
        fun activated(id: String, timeMs: Long)
        fun deactivated(id: String, timeMs: Long)
        /** The user changed them. */
        fun changed(shortcuts: List<PortalShortcut>)
    }

    fun opened(session: Session)
    fun closed(session: Session)

    /** All that the user has answered for [session]'s program, also with "none". */
    fun known(session: Session): List<PortalShortcut>

    /**
     * Let the user choose the keys for [wanted]. [done] runs once, with
     * all of them, or null if the user could not be asked.
     */
    fun ask(session: Session, wanted: List<WantedShortcut>, done: (List<PortalShortcut>?) -> Unit)
}

/**
 * The XDG desktop portal's GlobalShortcuts interface, version 2: key
 * combinations that reach a program while the user is in another window
 * (notes/shortcuts.md). The keys are the user's choice, made once.
 *
 * [SettingsPortal] hands calls for this interface to [call], and calls on
 * its sessions to [onObject].
 */
internal class GlobalShortcutsPortal(
    private val conn: DBusConnection,
    private val keeper: ShortcutKeeper,
) {
    private val calls = PortalCalls(conn)

    private inner class Session(val path: String, val sender: String, override val pid: Int) : ShortcutKeeper.Session {
        @Volatile override var program = calls.programOf(sender, pid)
        /** It asked what there is before it bound anything. */
        @Volatile var listed = false
        /** What it bound, for [configure]. */
        @Volatile var wanted: List<WantedShortcut> = emptyList()

        override fun activated(id: String, timeMs: Long) = tell("Activated", id, timeMs)
        override fun deactivated(id: String, timeMs: Long) = tell("Deactivated", id, timeMs)

        private fun tell(signal: String, id: String, timeMs: Long) {
            runCatching {
                conn.signal(SettingsPortal.PATH, IFACE, signal, "osta{sv}", listOf(path, id, timeMs, emptyMap<String, Variant>()), sender)
            }
        }

        override fun changed(shortcuts: List<PortalShortcut>) {
            // Also those without keys: the program may still show the old ones.
            runCatching { conn.signal(SettingsPortal.PATH, IFACE, "ShortcutsChanged", "o$SHORTCUTS", listOf(path, encode(shortcuts)), sender) }
        }
    }

    /** By object path. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    val properties: Map<String, Variant> = mapOf("version" to Variant("u", VERSION))

    fun call(msg: DBusMessage) {
        when (msg.member) {
            "CreateSession" -> createSession(msg)
            "BindShortcuts" -> bind(msg)
            "ListShortcuts" -> list(msg)
            "ConfigureShortcuts" -> configure(msg)
            else -> conn.error(msg, PortalCalls.ERR_UNKNOWN_METHOD, "no method $IFACE.${msg.member}")
        }
    }

    /** A call on a path below the portal's; false if it isn't one of ours. */
    fun onObject(msg: DBusMessage): Boolean {
        val session = sessions[msg.path]?.takeIf { it.sender == msg.sender } ?: return false
        calls.onObject(msg) { close(session) }
        return true
    }

    /** Bus client [name] is gone: so are its sessions. */
    fun senderGone(name: String) = sessions.values.filter { it.sender == name }.forEach(::close)

    /** The bus connection is gone. */
    fun closeAll() = sessions.values.toList().forEach(::close)

    private fun close(session: Session) {
        if (sessions.remove(session.path) != null) keeper.closed(session)
    }

    private fun createSession(msg: DBusMessage) {
        if (msg.signature != "a{sv}") throw DBusException("CreateSession takes a{sv}")
        val sender = calls.sender(msg)
        val options = calls.options(msg.body[0])
        val path = calls.session(sender, options)
        val request = calls.request(sender, options)
        val session = Session(path, sender, calls.pidOf(sender))
        if (sessions.putIfAbsent(path, session) != null) throw DBusException("the session exists")
        conn.reply(msg, "o", listOf(request))
        calls.respond(sender, request, PortalCalls.SUCCESS, mapOf("session_handle" to Variant("s", path)))
        keeper.opened(session)
    }

    private fun bind(msg: DBusMessage) {
        if (msg.signature != "o${SHORTCUTS}sa{sv}") throw DBusException("BindShortcuts takes o${SHORTCUTS}sa{sv}")
        val session = session(msg)
        val wanted = (msg.body[1] as List<*>).map { entry ->
            val (id, about) = entry as List<*>
            val options = calls.options(about)
            WantedShortcut(id as String, options["description"] as? String ?: "", options["preferred_trigger"] as? String ?: "")
        }
        val request = calls.request(session.sender, calls.options(msg.body[3]))
        session.wanted = wanted
        conn.reply(msg, "o", listOf(request))
        val ids = wanted.mapTo(HashSet()) { it.id }
        val known = keeper.known(session).filter { it.id in ids }
        // KeePassXC does this by itself at each start, once its button was
        // pressed. That is no time for a dialog: the button brings it again.
        val atStart = session.listed && session.program == KeePassXc.PROGRAM
        if (known.size == ids.size || atStart) return respond(session, request, known)
        keeper.ask(session, wanted) { answer ->
            if (answer == null) calls.respond(session.sender, request, PortalCalls.OTHER)
            else respond(session, request, answer)
        }
    }

    private fun list(msg: DBusMessage) {
        if (msg.signature != "oa{sv}") throw DBusException("ListShortcuts takes oa{sv}")
        val session = session(msg)
        val request = calls.request(session.sender, calls.options(msg.body[1]))
        session.listed = true
        conn.reply(msg, "o", listOf(request))
        respond(session, request, keeper.known(session))
    }

    private fun configure(msg: DBusMessage) {
        if (msg.signature != "osa{sv}") throw DBusException("ConfigureShortcuts takes osa{sv}")
        val session = session(msg)
        val wanted = session.wanted.ifEmpty { keeper.known(session).map { WantedShortcut(it.id, it.about, "") } }
        if (wanted.isEmpty()) throw DBusException("no shortcuts are bound")
        conn.reply(msg)
        // What came of it goes out as ShortcutsChanged.
        keeper.ask(session, wanted) {}
    }

    /** Those the user gave keys. */
    private fun respond(session: Session, request: String, all: List<PortalShortcut>) = calls.respond(
        session.sender, request, PortalCalls.SUCCESS,
        mapOf("shortcuts" to Variant(SHORTCUTS, encode(all.filter { it.trigger != null }))),
    )

    private fun encode(shortcuts: List<PortalShortcut>) = shortcuts.map {
        listOf(it.id, mapOf("description" to Variant("s", it.about), "trigger_description" to Variant("s", it.trigger.orEmpty())))
    }

    private fun session(msg: DBusMessage): Session {
        val session = sessions[msg.body[0]]?.takeIf { it.sender == msg.sender } ?: throw DBusException("no session ${msg.body[0]}")
        if (session.program == null) session.program = calls.programOf(session.sender, session.pid)
        return session
    }

    companion object {
        const val IFACE = "org.freedesktop.portal.GlobalShortcuts"
        private const val VERSION = 2L
        private const val SHORTCUTS = "a(sa{sv})"

        val INTROSPECTION = """
              <interface name="$IFACE">
                <method name="CreateSession"><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="handle" direction="out"/></method>
                <method name="BindShortcuts"><arg type="o" name="session_handle" direction="in"/><arg type="a(sa{sv})" name="shortcuts" direction="in"/><arg type="s" name="parent_window" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="request_handle" direction="out"/></method>
                <method name="ListShortcuts"><arg type="o" name="session_handle" direction="in"/><arg type="a{sv}" name="options" direction="in"/><arg type="o" name="request_handle" direction="out"/></method>
                <method name="ConfigureShortcuts"><arg type="o" name="session_handle" direction="in"/><arg type="s" name="parent_window" direction="in"/><arg type="a{sv}" name="options" direction="in"/></method>
                <signal name="Activated"><arg type="o" name="session_handle"/><arg type="s" name="shortcut_id"/><arg type="t" name="timestamp"/><arg type="a{sv}" name="options"/></signal>
                <signal name="Deactivated"><arg type="o" name="session_handle"/><arg type="s" name="shortcut_id"/><arg type="t" name="timestamp"/><arg type="a{sv}" name="options"/></signal>
                <signal name="ShortcutsChanged"><arg type="o" name="session_handle"/><arg type="a(sa{sv})" name="shortcuts"/></signal>
                <property name="version" type="u" access="read"/>
              </interface>
        """.trim('\n').trimEnd()
    }
}
