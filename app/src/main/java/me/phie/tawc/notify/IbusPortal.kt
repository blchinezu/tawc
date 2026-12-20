package me.phie.tawc.notify

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import me.phie.tawc.compositor.NativeBridge

/**
 * TAWC's IBus: IBus's own portal (`org.freedesktop.portal.IBus`) on a
 * distro's session bus, which IBus clients use with `IBUS_USE_PORTAL=1`
 * (`RootfsEnv`): Qt's IBus plugin and libibus (notes/text-input.md
 * "IBus"). No ibus-daemon and no engine: each input context becomes a
 * text input in the compositor (`text_input.rs`, `IbusEvent`), where the
 * usual keyboard rules apply, and the Android keyboard's text comes back
 * as `CommitText`, `UpdatePreeditText` and `DeleteSurroundingText`
 * signals to the context's owner.
 *
 * `ProcessKeyEvent` always answers "not handled", so keys keep going
 * through Xwayland. Replies and signals leave through one ordered queue,
 * which the compositor thread only adds to: text committed before a key
 * (a word, then Enter) is on the client's connection before the reply
 * about that key, and Qt handles them in that order.
 *
 * Surrounding text is never asked for (`RequireSurroundingText`): Qt
 * would also report the text of password fields, which it keeps out of
 * IBus otherwise. Caret positions are ignored: IBus says nothing about
 * taps, so the keyboard comes up on any tap while a field has focus.
 */
internal class IbusPortal(
    private val conn: DBusConnection,
    /** Where calls go: the compositor ([NativeBridge.nativeIbusEvent]); tests record them. */
    private val toCompositor: (kind: Int, bus: Int, ctx: Int, a: Int, b: Int) -> Unit =
        { kind, bus, ctx, a, b -> NativeBridge.nativeIbusEvent(kind, bus, ctx, a, b) },
) {
    /** Names this bus to the compositor ([NativeBridge.nativeIbusEvent]). */
    val id: Int = nextId.incrementAndGet()

    private class Context(val owner: String) {
        var clientCommitPreedit = false
        var contentType: List<Long> = listOf(0L, 0L)
    }

    private val lock = Any()
    private val contexts = HashMap<Int, Context>()
    private var lastContext = 0
    private val out = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ibus-$id-out").apply { isDaemon = true }
    }

    /** Own the portal name. False if something else holds it. */
    fun register(): Boolean {
        registry[id] = this
        val r = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su",
            listOf(NAME, NAME_FLAGS),
        )[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    /** The bus is gone: so are its contexts. */
    fun close() {
        registry.remove(id)
        synchronized(lock) { contexts.clear() }
        toCompositor(BUS_GONE, id, 0, 0, 0)
        out.shutdown()
    }

    /** [name] left the bus: its contexts go. */
    fun senderGone(name: String) {
        val gone = synchronized(lock) {
            val ids = contexts.filterValues { it.owner == name }.keys.toList()
            ids.forEach(contexts::remove)
            ids
        }
        for (ctx in gone) toCompositor(DESTROYED, id, ctx, 0, 0)
    }

    /** Handle [msg] if it is for the portal or one of its contexts; false leaves it to the caller. */
    fun handle(msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL) return false
        val path = msg.path ?: return false
        if (path != PATH && !path.startsWith(CONTEXT_PREFIX)) return false
        try {
            if (path == PATH) portal(msg) else context(msg, path)
        } catch (e: DBusException) {
            fail(msg, ERR_INVALID_ARGS, e.message ?: "invalid arguments")
        } catch (e: RuntimeException) {
            fail(msg, ERR_INVALID_ARGS, "invalid arguments")
        }
        return true
    }

    /** Text from the compositor for context [ctx] ([NativeBridge.onIbusSignal]). */
    fun signal(kind: Int, ctx: Int, text: String, a: Int, b: Int) {
        val owner = synchronized(lock) { contexts[ctx]?.owner } ?: return
        val path = CONTEXT_PREFIX + ctx
        when (kind) {
            SIGNAL_COMMIT -> emit(path, "CommitText", "v", listOf(ibusText(text)), owner)
            SIGNAL_PREEDIT ->
                emit(path, "UpdatePreeditText", "vub", listOf(ibusText(text), a.toLong(), b != 0), owner)
            SIGNAL_DELETE -> emit(path, "DeleteSurroundingText", "iu", listOf(a, b.toLong()), owner)
        }
    }

    private fun portal(msg: DBusMessage) {
        when {
            msg.iface == PEER && msg.member == "Ping" -> reply(msg)
            msg.iface == INTROSPECTABLE && msg.member == "Introspect" -> reply(msg, "s", listOf(PORTAL_XML))
            (msg.iface == null || msg.iface == PORTAL_IFACE) && msg.member == "CreateInputContext" -> {
                val owner = msg.sender ?: return fail(msg, ERR_INVALID_ARGS, "no sender")
                val pid = runCatching {
                    (conn.call(
                        DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
                        "GetConnectionUnixProcessID", "s", listOf(owner),
                    )[0] as Long).toInt()
                }.getOrDefault(0)
                val ctx = synchronized(lock) {
                    val ctx = ++lastContext
                    contexts[ctx] = Context(owner)
                    ctx
                }
                toCompositor(CREATED, id, ctx, pid, 0)
                reply(msg, "o", listOf(CONTEXT_PREFIX + ctx))
            }
            else -> unknown(msg)
        }
    }

    private fun context(msg: DBusMessage, path: String) {
        val ctx = path.removePrefix(CONTEXT_PREFIX).toIntOrNull()
        val c = ctx?.let { synchronized(lock) { contexts[it] } }
            ?: return fail(msg, ERR_UNKNOWN_OBJECT, "no object $path")
        // Only the context's creator may use it, as in IBus's own portal.
        if (msg.sender != c.owner) return fail(msg, ERR_ACCESS_DENIED, "Access denied")
        when (msg.iface) {
            PEER -> if (msg.member == "Ping") reply(msg) else unknown(msg)
            INTROSPECTABLE -> if (msg.member == "Introspect") reply(msg, "s", listOf(CONTEXT_XML)) else unknown(msg)
            PROPERTIES -> properties(msg, c, ctx)
            SERVICE_IFACE -> if (msg.member == "Destroy") {
                synchronized(lock) { contexts.remove(ctx) }
                toCompositor(DESTROYED, id, ctx, 0, 0)
                reply(msg)
            } else {
                unknown(msg)
            }
            null, CONTEXT_IFACE -> inputContext(msg, c, ctx)
            else -> unknown(msg)
        }
    }

    private fun inputContext(msg: DBusMessage, c: Context, ctx: Int) {
        when (msg.member) {
            "FocusIn" -> event(msg, FOCUS, ctx, 1)
            "FocusOut" -> event(msg, FOCUS, ctx, 0)
            "Reset" -> event(msg, RESET, ctx)
            "SetCapabilities" -> event(msg, CAPABILITIES, ctx, (msg.body[0] as Long).toInt())
            // No engine: every key goes on as it came.
            "ProcessKeyEvent" -> reply(msg, "b", listOf(false))
            "SetContentType" -> {
                c.contentType = listOf(msg.body[0] as Long, msg.body[1] as Long)
                event(msg, CONTENT_TYPE, ctx, c.contentType[0].toInt(), c.contentType[1].toInt())
            }
            // Not asked for, or of no use without taps (see the class doc).
            "SetSurroundingText", "SetCursorLocation", "SetCursorLocationRelative",
            "PropertyActivate", "SetEngine", "ProcessHandWritingEvent", "CancelHandWriting",
            "Enable", "Disable",
            -> reply(msg)
            "IsEnabled" -> reply(msg, "b", listOf(true))
            "GetEngine" -> fail(msg, ERR_FAILED, "no engine")
            else -> unknown(msg)
        }
    }

    private fun properties(msg: DBusMessage, c: Context, ctx: Int) {
        when (msg.member) {
            "Get" -> {
                val value = property(c, msg.body[1] as String)
                    ?: return fail(msg, ERR_UNKNOWN_PROPERTY, "no property ${msg.body[1]}")
                reply(msg, "v", listOf(value))
            }
            "GetAll" -> reply(
                msg, "a{sv}",
                listOf(PROPERTY_NAMES.associateWith { property(c, it)!! }),
            )
            "Set" -> {
                val v = (msg.body[2] as Variant).value
                when (msg.body[1] as String) {
                    "ContentType" -> {
                        val pair = v as List<*>
                        c.contentType = listOf(pair[0] as Long, pair[1] as Long)
                        event(msg, CONTENT_TYPE, ctx, c.contentType[0].toInt(), c.contentType[1].toInt())
                        return
                    }
                    "ClientCommitPreedit" -> c.clientCommitPreedit = (v as List<*>)[0] as Boolean
                    // Engines' sync key handling (IBus 1.5.29); nothing to post.
                    "PostProcessKeyEvent", "EffectivePostProcessKeyEvent" -> {}
                    else -> return fail(msg, ERR_UNKNOWN_PROPERTY, "no property ${msg.body[1]}")
                }
                reply(msg)
            }
            else -> unknown(msg)
        }
    }

    private fun property(c: Context, name: String): Variant? = when (name) {
        "ContentType" -> Variant("(uu)", c.contentType)
        "ClientCommitPreedit" -> Variant("(b)", listOf(c.clientCommitPreedit))
        "PostProcessKeyEvent" -> Variant("(a(yv))", listOf(emptyList<Any>()))
        "EffectivePostProcessKeyEvent" -> Variant("(b)", listOf(false))
        else -> null
    }

    /** Hands [kind] to the compositor, then answers [msg]. */
    private fun event(msg: DBusMessage, kind: Int, ctx: Int, a: Int = 0, b: Int = 0) {
        toCompositor(kind, id, ctx, a, b)
        reply(msg)
    }

    // Everything leaves through [out], in order (see the class doc).

    private fun reply(msg: DBusMessage, signature: String = "", body: List<Any?> = emptyList()) =
        send { conn.reply(msg, signature, body) }

    private fun fail(msg: DBusMessage, name: String, text: String) = send { conn.error(msg, name, text) }

    private fun unknown(msg: DBusMessage) = fail(msg, ERR_UNKNOWN_METHOD, "no method ${msg.iface}.${msg.member}")

    private fun emit(path: String, member: String, signature: String, body: List<Any?>, owner: String) =
        send { conn.signal(path, CONTEXT_IFACE, member, signature, body, owner) }

    private fun send(f: () -> Unit) {
        runCatching {
            out.execute {
                try {
                    f()
                } catch (e: Exception) {
                    Log.w("tawc-ibus", "send: ${e.message}")
                }
            }
        }
    }

    companion object {
        const val NAME = "org.freedesktop.portal.IBus"
        const val PATH = "/org/freedesktop/IBus"
        private const val CONTEXT_PREFIX = "/org/freedesktop/IBus/InputContext_"
        private const val PORTAL_IFACE = "org.freedesktop.IBus.Portal"
        private const val CONTEXT_IFACE = "org.freedesktop.IBus.InputContext"
        private const val SERVICE_IFACE = "org.freedesktop.IBus.Service"
        private const val PEER = "org.freedesktop.DBus.Peer"
        private const val INTROSPECTABLE = "org.freedesktop.DBus.Introspectable"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val ERR_UNKNOWN_METHOD = "org.freedesktop.DBus.Error.UnknownMethod"
        private const val ERR_UNKNOWN_OBJECT = "org.freedesktop.DBus.Error.UnknownObject"
        private const val ERR_UNKNOWN_PROPERTY = "org.freedesktop.DBus.Error.UnknownProperty"
        private const val ERR_INVALID_ARGS = "org.freedesktop.DBus.Error.InvalidArgs"
        private const val ERR_ACCESS_DENIED = "org.freedesktop.DBus.Error.AccessDenied"
        private const val ERR_FAILED = "org.freedesktop.DBus.Error.Failed"

        /** DBUS_NAME_FLAG_REPLACE_EXISTING | DO_NOT_QUEUE: TAWC's, not the distro's ibus-portal. */
        private const val NAME_FLAGS = 6L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L

        // nativeIbusEvent kinds (lib.rs).
        const val CREATED = 0
        const val DESTROYED = 1
        const val BUS_GONE = 2
        const val FOCUS = 3
        const val RESET = 4
        const val CAPABILITIES = 5
        const val CONTENT_TYPE = 6

        // onIbusSignal kinds (lib.rs ibus_signal_from_native).
        const val SIGNAL_COMMIT = 0
        const val SIGNAL_PREEDIT = 1
        const val SIGNAL_DELETE = 2

        private val PROPERTY_NAMES = listOf(
            "ContentType", "ClientCommitPreedit", "PostProcessKeyEvent", "EffectivePostProcessKeyEvent",
        )

        private val nextId = AtomicInteger(0)
        private val registry = ConcurrentHashMap<Int, IbusPortal>()

        /** Compositor thread: queue [kind] for context [ctx] of bus [bus]. */
        fun signal(kind: Int, bus: Int, ctx: Int, text: String, a: Int, b: Int) =
            registry[bus]?.signal(kind, ctx, text, a, b)

        /**
         * An IBusText as IBus serializes it (`IBusSerializable`): its type
         * name, no attachments, the text and an empty IBusAttrList, so the
         * client draws the preedit in its own style.
         */
        fun ibusText(text: String): Variant = Variant(
            "(sa{sv}sv)",
            listOf(
                "IBusText", emptyMap<String, Variant>(), text,
                Variant("(sa{sv}av)", listOf("IBusAttrList", emptyMap<String, Variant>(), emptyList<Variant>())),
            ),
        )

        private const val PORTAL_XML = """<node>
  <interface name="org.freedesktop.IBus.Portal">
    <method name="CreateInputContext"><arg direction="in" type="s"/><arg direction="out" type="o"/></method>
  </interface>
</node>"""

        private const val CONTEXT_XML = """<node>
  <interface name="org.freedesktop.IBus.InputContext">
    <method name="ProcessKeyEvent"><arg direction="in" type="u"/><arg direction="in" type="u"/><arg direction="in" type="u"/><arg direction="out" type="b"/></method>
    <method name="SetCursorLocation"><arg direction="in" type="i"/><arg direction="in" type="i"/><arg direction="in" type="i"/><arg direction="in" type="i"/></method>
    <method name="SetCursorLocationRelative"><arg direction="in" type="i"/><arg direction="in" type="i"/><arg direction="in" type="i"/><arg direction="in" type="i"/></method>
    <method name="FocusIn"/>
    <method name="FocusOut"/>
    <method name="Reset"/>
    <method name="SetCapabilities"><arg direction="in" type="u"/></method>
    <method name="SetSurroundingText"><arg direction="in" type="v"/><arg direction="in" type="u"/><arg direction="in" type="u"/></method>
    <signal name="CommitText"><arg type="v"/></signal>
    <signal name="UpdatePreeditText"><arg type="v"/><arg type="u"/><arg type="b"/></signal>
    <signal name="DeleteSurroundingText"><arg type="i"/><arg type="u"/></signal>
    <property name="ContentType" type="(uu)" access="readwrite"/>
    <property name="ClientCommitPreedit" type="(b)" access="readwrite"/>
    <property name="PostProcessKeyEvent" type="(a(yv))" access="read"/>
    <property name="EffectivePostProcessKeyEvent" type="(b)" access="write"/>
  </interface>
  <interface name="org.freedesktop.IBus.Service">
    <method name="Destroy"/>
  </interface>
</node>"""
    }
}
