package me.phie.tawc.notify

/** Raw pixels from an `image-data` hint, `(iiibiiay)` in the spec. */
class ImageData(
    val width: Int,
    val height: Int,
    val rowstride: Int,
    val hasAlpha: Boolean,
    val bitsPerSample: Int,
    val channels: Int,
    val data: ByteArray,
) {
    /**
     * ARGB pixels for `Bitmap.createBitmap`, or null when the format
     * isn't 8-bit RGB(A), the data is short, or the image is larger
     * than [maxSide] on a side.
     */
    fun toArgb(maxSide: Int = 1024): IntArray? {
        if (bitsPerSample != 8 || width <= 0 || height <= 0 || width > maxSide || height > maxSide) return null
        val ch = if (hasAlpha) 4 else 3
        if (channels != ch || rowstride < width * ch) return null
        // The last row may stop at its last pixel.
        if (data.size.toLong() < rowstride.toLong() * (height - 1) + width * ch) return null
        val out = IntArray(width * height)
        for (y in 0 until height) {
            var p = y * rowstride
            for (x in 0 until width) {
                val r = data[p].toInt() and 0xff
                val g = data[p + 1].toInt() and 0xff
                val b = data[p + 2].toInt() and 0xff
                val a = if (hasAlpha) data[p + 3].toInt() and 0xff else 0xff
                out[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                p += ch
            }
        }
        return out
    }

    companion object {
        fun from(v: Any?): ImageData? {
            val s = v as? List<*> ?: return null
            if (s.size != 7) return null
            return ImageData(
                width = s[0] as? Int ?: return null,
                height = s[1] as? Int ?: return null,
                rowstride = s[2] as? Int ?: return null,
                hasAlpha = s[3] as? Boolean ?: return null,
                bitsPerSample = s[4] as? Int ?: return null,
                channels = s[5] as? Int ?: return null,
                data = s[6] as? ByteArray ?: return null,
            )
        }
    }
}

/** One Linux notification, as the Android side shows it. */
data class LinuxNotification(
    val id: Long,
    val appName: String,
    /** The `desktop-entry` hint: the app's .desktop id, or empty. */
    val desktopEntry: String,
    val summary: String,
    val body: String,
    /** The app registered the "default" action: a tap means something to it. */
    val clickable: Boolean,
    /** Other actions as (key, label), in the app's order. */
    val buttons: List<Pair<String, String>>,
    val image: ImageData?,
    /** A guest path (or file:// URI) to an image, from `image-path` or `app_icon`. */
    val imagePath: String?,
    /** 0 low, 1 normal, 2 critical. */
    val urgency: Int,
    val silent: Boolean,
    /** An update of a notification already shown. */
    val replaced: Boolean,
)

/**
 * `org.freedesktop.Notifications` (Desktop Notifications spec 1.2) on
 * one distro's session bus. The Android side sees [Sink] calls and
 * reports taps and dismissals back through [invoke] and [dismissed].
 * Notifications outlive the program that sent them; [isLive] says
 * whether that program can still take a click.
 */
class NotificationServer(
    private val conn: DBusConnection,
    private val sink: Sink,
    private val version: String,
    /** Other services on the same connection: true if it handled the call. */
    private val other: ((DBusMessage) -> Boolean)? = null,
    /** A bus client (unique name) disconnected. */
    private val clientGone: ((String) -> Unit)? = null,
    /** Every signal that arrives. */
    private val signals: ((DBusMessage) -> Unit)? = null,
) {
    interface Sink {
        /** Show [n], replacing an earlier one with the same id. */
        fun show(n: LinuxNotification)

        /** The app withdrew notification [id]. */
        fun withdraw(id: Long)
    }

    private class Record(val sender: String, val pid: Int, val actions: Set<String>)

    private val lock = Any()
    private val records = HashMap<Long, Record>()
    private val gone = HashSet<String>()
    private val pids = HashMap<String, Int>()
    private var lastId = 0L

    val isOpen: Boolean get() = conn.isOpen

    /**
     * Start handling calls; own the name too if [ownName]. False if
     * another server holds the name and won't let go.
     */
    fun register(ownName: Boolean = true): Boolean {
        conn.handler = ::onMessage
        conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "AddMatch", "s",
            listOf("type='signal',sender='${DBusConnection.BUS}',member='NameOwnerChanged'"),
        )
        return !ownName || setOwnName(true)
    }

    /** Take or give up the notification service name (the setting changed). */
    fun setOwnName(own: Boolean): Boolean {
        if (!own) {
            runCatching {
                conn.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "ReleaseName", "s", listOf(NAME))
            }
            return true
        }
        val r = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su",
            listOf(NAME, NAME_FLAGS),
        )[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    fun close() = conn.close()

    /** Notification [id] exists and the program that sent it is still connected. */
    fun isLive(id: Long): Boolean = synchronized(lock) {
        val r = records[id] ?: return false
        r.sender !in gone
    }

    /** The sender's pid, or 0 if unknown. */
    fun pidOf(id: Long): Int = synchronized(lock) { records[id]?.pid ?: 0 }

    /**
     * The user picked [action] ("default" for a tap on the body). Sends
     * [token] first so the app can raise its window, then closes the
     * notification as the spec asks for non-resident ones. Returns
     * whether the app had registered [action].
     */
    fun invoke(id: Long, action: String, token: String?): Boolean {
        val r = synchronized(lock) { records.remove(id) } ?: return false
        val known = action in r.actions
        runCatching {
            if (known) {
                if (token != null) emit(r, "ActivationToken", "us", listOf(id, token))
                emit(r, "ActionInvoked", "us", listOf(id, action))
            }
            emit(r, "NotificationClosed", "uu", listOf(id, CLOSED_DISMISSED))
        }
        return known
    }

    /** The user swiped notification [id] away. */
    fun dismissed(id: Long) {
        val r = synchronized(lock) { records.remove(id) } ?: return
        runCatching { emit(r, "NotificationClosed", "uu", listOf(id, CLOSED_DISMISSED)) }
    }

    /** Signals go to the sender only: other clients have no use for them. */
    private fun emit(r: Record, member: String, signature: String, body: List<Any?>) =
        conn.signal(PATH, IFACE, member, signature, body, r.sender.ifEmpty { null })

    private fun onMessage(msg: DBusMessage) {
        if (msg.type == DBusMessage.SIGNAL) signals?.invoke(msg)
        when (msg.type) {
            DBusMessage.SIGNAL -> if (msg.member == "NameOwnerChanged" && msg.sender == DBusConnection.BUS) {
                val name = msg.body.getOrNull(0) as? String ?: return
                val newOwner = msg.body.getOrNull(2) as? String ?: return
                if (newOwner.isEmpty() && name.startsWith(":")) {
                    synchronized(lock) {
                        if (records.values.any { it.sender == name }) gone += name
                        pids.remove(name)
                    }
                    clientGone?.invoke(name)
                }
            }
            DBusMessage.METHOD_CALL -> try {
                if (other?.invoke(msg) == true) return
                handleCall(msg)
            } catch (e: DBusException) {
                conn.error(msg, ERR_INVALID_ARGS, e.message ?: "invalid arguments")
            } catch (e: ClassCastException) {
                conn.error(msg, ERR_INVALID_ARGS, "invalid arguments")
            }
        }
    }

    private fun handleCall(msg: DBusMessage) {
        val iface = msg.iface
        when {
            iface == PEER -> if (msg.member == "Ping") conn.reply(msg) else unknown(msg)
            iface == INTROSPECTABLE && msg.member == "Introspect" ->
                conn.reply(msg, "s", listOf(if (msg.path == PATH) INTROSPECTION else "<node/>"))
            msg.path != PATH -> conn.error(msg, ERR_UNKNOWN_OBJECT, "no object ${msg.path}")
            iface == PROPERTIES && msg.member == "GetAll" -> conn.reply(msg, "a{sv}", listOf(emptyMap<String, Variant>()))
            iface == null || iface == IFACE -> when (msg.member) {
                "Notify" -> notify(msg)
                "CloseNotification" -> closeNotification(msg)
                "GetCapabilities" -> conn.reply(msg, "as", listOf(CAPABILITIES))
                "GetServerInformation" -> conn.reply(msg, "ssss", listOf("TAWC", "TAWC", version, SPEC_VERSION))
                else -> unknown(msg)
            }
            else -> unknown(msg)
        }
    }

    private fun unknown(msg: DBusMessage) =
        conn.error(msg, ERR_UNKNOWN_METHOD, "no method ${msg.iface}.${msg.member}")

    private fun notify(msg: DBusMessage) {
        if (msg.signature != "susssasa{sv}i") throw DBusException("Notify takes susssasa{sv}i")
        val b = msg.body
        val appName = b[0] as String
        val replaces = b[1] as Long
        val appIcon = b[2] as String
        val actionList = (b[5] as List<*>).map { it as String }
        val hints = (b[6] as Map<*, *>).entries.associate { (k, v) -> k as String to (v as Variant).value }
        val sender = msg.sender ?: ""

        val actions = LinkedHashMap<String, String>()
        for (i in 0 until actionList.size / 2) actions.putIfAbsent(actionList[2 * i], actionList[2 * i + 1])
        val pid = senderPid(sender, hints["sender-pid"])
        val (id, replaced) = synchronized(lock) {
            val reuse = replaces != 0L && records.containsKey(replaces)
            if (!reuse) lastId = if (lastId >= 0xffffffffL) 1 else lastId + 1
            val id = if (reuse) replaces else lastId
            records[id] = Record(sender, pid, actions.keys.toSet())
            id to reuse
        }
        conn.reply(msg, "u", listOf(id))

        val image = ImageData.from(hints["image-data"])
            ?: ImageData.from(hints["image_data"])
        val path = (hints["image-path"] as? String ?: hints["image_path"] as? String)
            ?.takeIf { it.isNotEmpty() }
            ?: appIcon.takeIf { it.startsWith("/") || it.startsWith("file://") }
        sink.show(
            LinuxNotification(
                id = id,
                appName = appName,
                desktopEntry = hints["desktop-entry"] as? String ?: "",
                summary = b[3] as String,
                body = b[4] as String,
                clickable = DEFAULT_ACTION in actions,
                buttons = actions.filterKeys { it != DEFAULT_ACTION }.toList(),
                image = if (path == null) image ?: ImageData.from(hints["icon_data"]) else image,
                imagePath = if (image == null) path else null,
                urgency = (hints["urgency"] as? Int) ?: 1,
                silent = hints["suppress-sound"] as? Boolean ?: false,
                replaced = replaced,
            ),
        )
    }

    private fun closeNotification(msg: DBusMessage) {
        val id = msg.body.getOrNull(0) as? Long ?: throw DBusException("CloseNotification takes u")
        val r = synchronized(lock) { records.remove(id) }
        conn.reply(msg)
        if (r != null) {
            sink.withdraw(id)
            emit(r, "NotificationClosed", "uu", listOf(id, CLOSED_BY_CALL))
        }
    }

    /** libnotify sends `sender-pid`; others are asked of the bus, once. */
    private fun senderPid(sender: String, hint: Any?): Int {
        (hint as? Number)?.toInt()?.takeIf { it > 0 }?.let { return it }
        if (sender.isEmpty()) return 0
        synchronized(lock) { pids[sender] }?.let { return it }
        val pid = runCatching {
            (conn.call(
                DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
                "GetConnectionUnixProcessID", "s", listOf(sender),
            )[0] as Long).toInt()
        }.getOrDefault(0)
        synchronized(lock) { pids[sender] = pid }
        return pid
    }

    companion object {
        const val NAME = "org.freedesktop.Notifications"
        const val PATH = "/org/freedesktop/Notifications"
        const val IFACE = "org.freedesktop.Notifications"
        const val DEFAULT_ACTION = "default"
        const val SPEC_VERSION = "1.2"

        /**
         * "body" and "actions" are what Chromium requires and Firefox
         * needs for clickable notifications. No "body-markup": bodies
         * arrive as plain text. "persistence": Android keeps them.
         */
        val CAPABILITIES = listOf("actions", "body", "icon-static", "persistence")

        private const val PEER = "org.freedesktop.DBus.Peer"
        private const val INTROSPECTABLE = "org.freedesktop.DBus.Introspectable"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val ERR_UNKNOWN_METHOD = "org.freedesktop.DBus.Error.UnknownMethod"
        private const val ERR_UNKNOWN_OBJECT = "org.freedesktop.DBus.Error.UnknownObject"
        private const val ERR_INVALID_ARGS = "org.freedesktop.DBus.Error.InvalidArgs"

        /** DBUS_NAME_FLAG_REPLACE_EXISTING | DBUS_NAME_FLAG_DO_NOT_QUEUE. */
        private const val NAME_FLAGS = 2L or 4L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L
        private const val CLOSED_DISMISSED = 2L
        private const val CLOSED_BY_CALL = 3L

        private val INTROSPECTION = """
            <node>
              <interface name="$IFACE">
                <method name="GetCapabilities"><arg direction="out" type="as"/></method>
                <method name="Notify">
                  <arg direction="in" type="s"/><arg direction="in" type="u"/><arg direction="in" type="s"/>
                  <arg direction="in" type="s"/><arg direction="in" type="s"/><arg direction="in" type="as"/>
                  <arg direction="in" type="a{sv}"/><arg direction="in" type="i"/><arg direction="out" type="u"/>
                </method>
                <method name="CloseNotification"><arg direction="in" type="u"/></method>
                <method name="GetServerInformation">
                  <arg direction="out" type="s"/><arg direction="out" type="s"/>
                  <arg direction="out" type="s"/><arg direction="out" type="s"/>
                </method>
                <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
                <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
                <signal name="ActivationToken"><arg type="u"/><arg type="s"/></signal>
              </interface>
            </node>
        """.trimIndent()
    }
}
