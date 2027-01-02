package me.phie.tawc.notify

import me.phie.tawc.keepass.KeePassXc
import java.io.File

/**
 * What the portals that answer through requests and sessions have in common
 * ([ScreenCastPortal], [GlobalShortcutsPortal], [RemoteDesktopPortal],
 * [LocationPortal]): a method returns a request's path, and a signal on it
 * brings the answer.
 */
internal class PortalCalls(private val conn: DBusConnection) {
    private var counter = 0

    fun sender(msg: DBusMessage): String = msg.sender ?: throw DBusException("no sender")

    fun options(v: Any?): Map<String, Any?> =
        (v as Map<*, *>).entries.associate { (k, value) -> k as String to (value as Variant).value }

    fun session(sender: String, options: Map<String, Any?>) = objectPath(SESSION_PATH, sender, options["session_handle_token"])

    fun request(sender: String, options: Map<String, Any?>) = objectPath(REQUEST_PATH, sender, options["handle_token"])

    /** `<base>/<sender>/<token>`, which apps work out for themselves. */
    private fun objectPath(base: String, sender: String, token: Any?): String {
        val t = token as? String ?: synchronized(this) { "tawc${++counter}" }
        if (!TOKEN.matches(t)) throw DBusException("bad token")
        return base + sender.removePrefix(":").replace('.', '_') + "/" + t
    }

    fun respond(sender: String, request: String, code: Long, results: Map<String, Variant> = emptyMap()) {
        runCatching { conn.signal(request, REQUEST, "Response", "ua{sv}", listOf(code, results), sender) }
    }

    /** Tell [sender] that a session is over that it didn't close itself. */
    fun closed(sender: String, session: String) {
        runCatching { conn.signal(session, SESSION, "Closed", "a{sv}", listOf(emptyMap<String, Variant>()), sender) }
    }

    /** The process behind [sender], or 0. */
    fun pidOf(sender: String): Int = runCatching {
        (conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
            "GetConnectionUnixProcessID", "s", listOf(sender),
        )[0] as Long).toInt()
    }.getOrDefault(0)

    /**
     * The program behind [sender], whose process is [pid], as `/proc` names
     * it. KeePassXC protects its memory (`PR_SET_DUMPABLE`), and Android
     * hides such a process from the app too: its name on the bus tells,
     * which it takes only after its first calls.
     */
    fun programOf(sender: String, pid: Int): String? {
        val comm = if (pid <= 0) null else runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull()
        if (!comm.isNullOrEmpty()) return comm
        val keePassXc = runCatching {
            conn.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "GetNameOwner", "s", listOf(KeePassXc.BUS_NAME))[0]
        }.getOrNull()
        return KeePassXc.PROGRAM.takeIf { keePassXc == sender }
    }

    /** A call on the session or request [msg] is for, which is the caller's; [close] ends it. */
    fun onObject(msg: DBusMessage, close: () -> Unit) {
        val isSession = msg.path?.startsWith(SESSION_PATH) == true
        when {
            msg.member == "Close" && (msg.iface ?: SESSION) in setOf(SESSION, REQUEST) -> {
                close()
                conn.reply(msg)
            }
            msg.iface == PROPERTIES && msg.member == "GetAll" ->
                conn.reply(msg, "a{sv}", listOf(if (isSession) mapOf("version" to Variant("u", 1L)) else emptyMap()))
            else -> conn.error(msg, ERR_UNKNOWN_METHOD, "no method ${msg.iface}.${msg.member}")
        }
    }

    companion object {
        const val SESSION_PATH = "${SettingsPortal.PATH}/session/"
        const val REQUEST_PATH = "${SettingsPortal.PATH}/request/"
        private const val SESSION = "org.freedesktop.portal.Session"
        private const val REQUEST = "org.freedesktop.portal.Request"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        const val ERR_UNKNOWN_METHOD = "org.freedesktop.DBus.Error.UnknownMethod"
        const val ERR_UNKNOWN_OBJECT = "org.freedesktop.DBus.Error.UnknownObject"
        const val ERR_FAILED = "org.freedesktop.portal.Error.Failed"

        const val SUCCESS = 0L
        const val CANCELLED = 1L
        const val OTHER = 2L
        private val TOKEN = Regex("[A-Za-z0-9_]{1,255}")
    }
}
