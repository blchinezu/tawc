package me.phie.tawc.notify

/**
 * The XDG desktop portal's Settings interface, version 2, on a distro's
 * session bus (notes/appearance.md). TAWC owns
 * `org.freedesktop.portal.Desktop` so libadwaita, GTK, Firefox,
 * Chromium and Qt find the light / dark preference and accent colour
 * there. The only other interfaces are those of [screenCast], [shortcuts],
 * [remote] and [location]; calls to the rest fail at once, which those
 * toolkits treat as "no portal" (file dialogs fall back to their own).
 *
 * Shares the bus connection with [NotificationServer], which hands
 * calls for [PATH] here ([handle]). [values] is read on every call;
 * [update] signals what changed since the last call to it.
 */
internal class SettingsPortal(
    private val conn: DBusConnection,
    private val screenCast: ScreenCastPortal? = null,
    private val shortcuts: GlobalShortcutsPortal? = null,
    private val remote: RemoteDesktopPortal? = null,
    private val location: LocationPortal? = null,
    private val values: () -> Map<String, Map<String, Variant>>,
) {
    private val lock = Any()
    private var announced: Map<String, Map<String, Variant>>? = null

    /** Own the portal name. False if something else holds it. */
    fun register(): Boolean {
        synchronized(lock) { announced = values() }
        val r = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su",
            listOf(NAME, NAME_FLAGS),
        )[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    /** Emit `SettingChanged` for every value that differs from the last [update]. */
    fun update() {
        val now = values()
        val changed = synchronized(lock) {
            val before = announced ?: emptyMap()
            announced = now
            changes(before, now)
        }
        for ((ns, key, value) in changed) {
            runCatching { conn.signal(PATH, IFACE, "SettingChanged", "ssv", listOf(ns, key, value)) }
        }
    }

    /** Handle [msg] if it is for the portal; false leaves it to the caller. */
    fun handle(msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL) return false
        if (msg.path != PATH && !onObject(msg.path)) return false
        try {
            if (msg.path == PATH) dispatch(msg)
            else if (screenCast?.onObject(msg) != true && shortcuts?.onObject(msg) != true &&
                remote?.onObject(msg) != true && location?.onObject(msg) != true
            ) {
                conn.error(msg, PortalCalls.ERR_UNKNOWN_OBJECT, "no object ${msg.path}")
            }
        } catch (e: DBusException) {
            conn.error(msg, ERR_INVALID_ARGS, e.message ?: "invalid arguments")
        } catch (e: RuntimeException) {
            conn.error(msg, ERR_INVALID_ARGS, "invalid arguments")
        }
        return true
    }

    /** A session's or a request's path, of whichever interface. */
    private fun onObject(path: String?): Boolean =
        path != null && (path.startsWith(PortalCalls.SESSION_PATH) || path.startsWith(PortalCalls.REQUEST_PATH))

    private fun dispatch(msg: DBusMessage) {
        when (msg.iface) {
            PEER -> if (msg.member == "Ping") conn.reply(msg) else unknownMethod(msg)
            INTROSPECTABLE -> if (msg.member == "Introspect") conn.reply(msg, "s", listOf(INTROSPECTION)) else unknownMethod(msg)
            PROPERTIES -> properties(msg)
            IFACE, null -> settings(msg)
            ScreenCastPortal.IFACE -> screenCast?.call(msg) ?: unknownInterface(msg, msg.iface)
            GlobalShortcutsPortal.IFACE -> shortcuts?.call(msg) ?: unknownInterface(msg, msg.iface)
            RemoteDesktopPortal.IFACE -> remote?.call(msg) ?: unknownInterface(msg, msg.iface)
            LocationPortal.IFACE -> location?.call(msg) ?: unknownInterface(msg, msg.iface)
            else -> unknownInterface(msg, msg.iface)
        }
    }

    private fun settings(msg: DBusMessage) {
        val all = values()
        when (msg.member) {
            "ReadAll" -> {
                if (msg.signature != "as") throw DBusException("ReadAll takes as")
                val patterns = (msg.body[0] as List<*>).map { it as String }
                conn.reply(msg, "a{sa{sv}}", listOf(all.filterKeys { ns -> matches(patterns, ns) }))
            }
            "ReadOne", "Read" -> {
                if (msg.signature != "ss") throw DBusException("${msg.member} takes ss")
                val ns = msg.body[0] as String
                val key = msg.body[1] as String
                val value = all[ns]?.get(key)
                if (value == null) {
                    conn.error(msg, ERR_NOT_FOUND, "Requested setting not found")
                } else {
                    // Read (version 1) wraps the value in one more variant.
                    conn.reply(msg, "v", listOf(if (msg.member == "Read") Variant("v", value) else value))
                }
            }
            else -> unknownMethod(msg)
        }
    }

    private fun properties(msg: DBusMessage) {
        val iface = msg.body.getOrNull(0) as? String
        val all = when (iface) {
            IFACE -> mapOf("version" to VERSION)
            ScreenCastPortal.IFACE -> screenCast?.properties
            GlobalShortcutsPortal.IFACE -> shortcuts?.properties
            RemoteDesktopPortal.IFACE -> remote?.properties
            LocationPortal.IFACE -> location?.properties
            else -> null
        } ?: return unknownInterface(msg, iface)
        when (msg.member) {
            "Get" -> all[msg.body.getOrNull(1)]?.let { conn.reply(msg, "v", listOf(it)) }
                ?: conn.error(msg, ERR_UNKNOWN_PROPERTY, "no property ${msg.body.getOrNull(1)}")
            "GetAll" -> conn.reply(msg, "a{sv}", listOf(all))
            "Set" -> conn.error(msg, ERR_PROPERTY_READ_ONLY, "read-only")
            else -> unknownMethod(msg)
        }
    }

    private fun unknownInterface(msg: DBusMessage, iface: String?) =
        conn.error(msg, ERR_UNKNOWN_INTERFACE, "no interface $iface")

    private fun unknownMethod(msg: DBusMessage) =
        conn.error(msg, ERR_UNKNOWN_METHOD, "no method ${msg.iface}.${msg.member}")

    companion object {
        const val NAME = "org.freedesktop.portal.Desktop"
        const val PATH = "/org/freedesktop/portal/desktop"
        const val IFACE = "org.freedesktop.portal.Settings"
        const val APPEARANCE = "org.freedesktop.appearance"
        const val GNOME_INTERFACE = "org.gnome.desktop.interface"

        private val VERSION = Variant("u", 2L)
        private const val PEER = "org.freedesktop.DBus.Peer"
        private const val INTROSPECTABLE = "org.freedesktop.DBus.Introspectable"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val ERR_UNKNOWN_METHOD = "org.freedesktop.DBus.Error.UnknownMethod"
        private const val ERR_UNKNOWN_INTERFACE = "org.freedesktop.DBus.Error.UnknownInterface"
        private const val ERR_UNKNOWN_PROPERTY = "org.freedesktop.DBus.Error.UnknownProperty"
        private const val ERR_PROPERTY_READ_ONLY = "org.freedesktop.DBus.Error.PropertyReadOnly"
        private const val ERR_INVALID_ARGS = "org.freedesktop.DBus.Error.InvalidArgs"
        private const val ERR_NOT_FOUND = "org.freedesktop.portal.Error.NotFound"
        private const val NAME_FLAGS = 2L or 4L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L

        private val INTROSPECTION = """
            <node>
              <interface name="$IFACE">
                <method name="ReadAll"><arg type="as" name="namespaces" direction="in"/><arg type="a{sa{sv}}" name="value" direction="out"/></method>
                <method name="Read"><arg type="s" name="namespace" direction="in"/><arg type="s" name="key" direction="in"/><arg type="v" name="value" direction="out"/></method>
                <method name="ReadOne"><arg type="s" name="namespace" direction="in"/><arg type="s" name="key" direction="in"/><arg type="v" name="value" direction="out"/></method>
                <signal name="SettingChanged"><arg type="s" name="namespace"/><arg type="s" name="key"/><arg type="v" name="value"/></signal>
                <property name="version" type="u" access="read"/>
              </interface>
${ScreenCastPortal.INTROSPECTION}
${GlobalShortcutsPortal.INTROSPECTION}
${RemoteDesktopPortal.INTROSPECTION}
${LocationPortal.INTROSPECTION}
            </node>
        """.trimIndent()

        /** Spec globbing: empty matches all; a trailing `*` matches a prefix. */
        fun matches(patterns: List<String>, ns: String): Boolean =
            patterns.isEmpty() || patterns.any { p ->
                if (p.endsWith("*")) ns.startsWith(p.dropLast(1)) else ns == p
            }

        /** (namespace, key, new value) for every key added or changed from [before] to [after]. */
        fun changes(
            before: Map<String, Map<String, Variant>>,
            after: Map<String, Map<String, Variant>>,
        ): List<Triple<String, String, Variant>> =
            after.flatMap { (ns, keys) ->
                keys.mapNotNull { (key, value) ->
                    Triple(ns, key, value).takeIf { before[ns]?.get(key) != value }
                }
            }
    }
}
