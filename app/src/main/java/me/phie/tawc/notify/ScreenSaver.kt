package me.phie.tawc.notify

/**
 * `org.freedesktop.ScreenSaver` on a distro's session bus: programs ask
 * here for the screen to stay on while a video plays (notes/launcher.md
 * "Keep screen on"). Firefox tries it first, and unlike the Wayland way
 * (`keep_on.rs`) it can ask while its window isn't in front, like after
 * "play" on the media notification. VLC knows only this one.
 *
 * Shares the connection with [NotificationServer], which hands calls and
 * the end of clients here. [changed] gets the pids that ask, each time.
 */
internal class ScreenSaver(private val conn: DBusConnection, private val changed: (Set<Int>) -> Unit) {
    private class Hold(val sender: String, val pid: Int)

    private val holds = HashMap<Long, Hold>()
    private var last = 0L

    /** Own the name. False if something else holds it. */
    fun register(): Boolean {
        val r = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, NAME_FLAGS),
        )[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    /** Handle [msg] if it is for the screen saver; false leaves it to the caller. */
    fun handle(msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL || msg.path !in PATHS || (msg.iface != null && msg.iface != NAME)) return false
        when (msg.member) {
            "Inhibit" -> {
                if (msg.signature != "ss") throw DBusException("Inhibit takes ss")
                val sender = msg.sender.orEmpty()
                val pid = (conn.call(
                    DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
                    "GetConnectionUnixProcessID", "s", listOf(sender),
                )[0] as Long).toInt()
                val cookie = synchronized(holds) { (++last).also { holds[it] = Hold(sender, pid) } }
                conn.reply(msg, "u", listOf(cookie))
                tell()
            }
            "UnInhibit" -> {
                val cookie = msg.body.getOrNull(0) as? Long ?: throw DBusException("UnInhibit takes u")
                synchronized(holds) { if (holds[cookie]?.sender == msg.sender) holds.remove(cookie) }
                conn.reply(msg)
                tell()
            }
            "GetActive" -> conn.reply(msg, "b", listOf(false))
            "SimulateUserActivity" -> conn.reply(msg)
            else -> conn.error(msg, "org.freedesktop.DBus.Error.UnknownMethod", "no method ${msg.member}")
        }
        return true
    }

    /** A bus client is gone, without taking its request back. */
    fun senderGone(name: String) {
        if (synchronized(holds) { holds.values.removeAll { it.sender == name } }) tell()
    }

    /** The bus is gone. */
    fun close() {
        synchronized(holds) { holds.clear() }
        tell()
    }

    private fun tell() = changed(synchronized(holds) { holds.values.mapTo(HashSet()) { it.pid } })

    companion object {
        const val NAME = "org.freedesktop.ScreenSaver"
        private val PATHS = setOf("/ScreenSaver", "/org/freedesktop/ScreenSaver")
        private const val NAME_FLAGS = 2L or 4L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L
    }
}
