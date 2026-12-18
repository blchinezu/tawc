package me.phie.tawc.notify

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/*
 * The parts of D-Bus TAWC's notification server needs (spec "Message
 * Protocol"): EXTERNAL auth, the wire format, method calls, replies and
 * signals. File descriptors can be sent, not received. No introspection
 * data beyond a fixed string.
 *
 * Kotlin values: y n q i h as Int, b Boolean, u x t Long, d Double,
 * s o g String, v [Variant], ay ByteArray, a{..} Map (insertion order),
 * other arrays and structs List.
 */

/** A D-Bus variant: one complete type [signature] and its [value]. */
data class Variant(val signature: String, val value: Any?)

class DBusException(message: String, val errorName: String? = null) : Exception(message)

internal object DBusSig {
    /** The complete types of [sig], in order. */
    fun split(sig: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < sig.length) {
            val end = typeEnd(sig, i)
            out += sig.substring(i, end)
            i = end
        }
        return out
    }

    /** End (exclusive) of the complete type starting at [start]. */
    fun typeEnd(sig: String, start: Int): Int {
        if (start >= sig.length) throw DBusException("truncated signature '$sig'")
        return when (val c = sig[start]) {
            'a' -> typeEnd(sig, start + 1)
            '(', '{' -> {
                val close = if (c == '(') ')' else '}'
                var i = start + 1
                while (i < sig.length && sig[i] != close) i = typeEnd(sig, i)
                if (i >= sig.length) throw DBusException("unclosed '$c' in '$sig'")
                i + 1
            }
            'y', 'b', 'n', 'q', 'i', 'u', 'x', 't', 'd', 's', 'o', 'g', 'v', 'h' -> start + 1
            else -> throw DBusException("bad type '$c' in '$sig'")
        }
    }

    fun align(type: Char): Int = when (type) {
        'y', 'g', 'v' -> 1
        'n', 'q' -> 2
        'b', 'i', 'u', 's', 'o', 'a', 'h' -> 4
        'x', 't', 'd', '(', '{' -> 8
        else -> throw DBusException("bad type '$type'")
    }

    /** Key and value types of a dict entry type `{kv}`. */
    fun entry(type: String): Pair<String, String> {
        val parts = split(type.substring(1, type.length - 1))
        if (parts.size != 2) throw DBusException("bad dict entry '$type'")
        return parts[0] to parts[1]
    }
}

/** Little-endian marshaller. Alignment is relative to the buffer start. */
internal class DBusWriter {
    private var buf = ByteArray(128)
    var size = 0
        private set

    fun toByteArray(): ByteArray = buf.copyOf(size)

    private fun ensure(n: Int) {
        if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
    }

    fun byte(v: Int) {
        ensure(1)
        buf[size++] = v.toByte()
    }

    fun bytes(b: ByteArray) {
        ensure(b.size)
        System.arraycopy(b, 0, buf, size, b.size)
        size += b.size
    }

    fun pad(n: Int) {
        while (size % n != 0) byte(0)
    }

    private fun putU32(pos: Int, v: Long) {
        for (k in 0 until 4) buf[pos + k] = (v ushr (8 * k)).toByte()
    }

    fun u32(v: Long) {
        pad(4)
        ensure(4)
        putU32(size, v)
        size += 4
    }

    private fun u16(v: Int) {
        pad(2)
        byte(v)
        byte(v ushr 8)
    }

    private fun u64(v: Long) {
        pad(8)
        for (k in 0 until 8) byte((v ushr (8 * k)).toInt())
    }

    fun write(sig: String, values: List<Any?>) {
        val types = DBusSig.split(sig)
        if (types.size != values.size) {
            throw DBusException("signature '$sig' wants ${types.size} values, got ${values.size}")
        }
        for (k in types.indices) value(types[k], values[k])
    }

    fun value(type: String, v: Any?) {
        when (type[0]) {
            'y' -> byte(num(v).toInt())
            'b' -> u32(if (v as? Boolean ?: throw DBusException("not a boolean: $v")) 1 else 0)
            'n', 'q' -> u16(num(v).toInt())
            'i', 'h' -> u32(num(v).toLong() and 0xffffffffL)
            'u' -> u32(num(v).toLong())
            'x', 't' -> u64(num(v).toLong())
            'd' -> u64(java.lang.Double.doubleToRawLongBits(num(v).toDouble()))
            's', 'o' -> {
                val b = utf8(v)
                u32(b.size.toLong())
                bytes(b)
                byte(0)
            }
            'g' -> {
                val b = utf8(v)
                byte(b.size)
                bytes(b)
                byte(0)
            }
            'v' -> {
                val variant = v as? Variant ?: throw DBusException("not a variant: $v")
                value("g", variant.signature)
                value(variant.signature, variant.value)
            }
            'a' -> array(type.substring(1), v)
            '(' -> {
                pad(8)
                val fields = DBusSig.split(type.substring(1, type.length - 1))
                val items = v as? List<*> ?: throw DBusException("not a struct: $v")
                if (items.size != fields.size) throw DBusException("struct '$type' wants ${fields.size} fields")
                for (k in fields.indices) value(fields[k], items[k])
            }
            else -> throw DBusException("cannot write '$type'")
        }
    }

    private fun array(elem: String, v: Any?) {
        u32(0)
        val lenPos = size - 4
        // Padding to the first element is not part of the length.
        pad(DBusSig.align(elem[0]))
        val start = size
        when {
            elem == "y" && v is ByteArray -> bytes(v)
            elem[0] == '{' -> {
                val (kt, vt) = DBusSig.entry(elem)
                val map = v as? Map<*, *> ?: throw DBusException("not a dict: $v")
                for ((mk, mv) in map) {
                    pad(8)
                    value(kt, mk)
                    value(vt, mv)
                }
            }
            else -> {
                val list = v as? List<*> ?: throw DBusException("not an array: $v")
                for (e in list) value(elem, e)
            }
        }
        putU32(lenPos, (size - start).toLong())
    }

    private fun num(v: Any?): Number = v as? Number ?: throw DBusException("not a number: $v")

    private fun utf8(v: Any?): ByteArray =
        (v as? String ?: throw DBusException("not a string: $v")).toByteArray(Charsets.UTF_8)
}

/** Unmarshaller over [buf] up to [end]; alignment is relative to index 0. */
internal class DBusReader(
    private val buf: ByteArray,
    var pos: Int,
    private val end: Int,
    private val little: Boolean,
) {
    private var depth = 0

    fun read(sig: String): List<Any?> = DBusSig.split(sig).map { value(it) }

    private fun need(n: Long) {
        if (n < 0 || pos + n > end) throw DBusException("message truncated")
    }

    fun align(n: Int) {
        val p = (pos + n - 1) / n * n
        need((p - pos).toLong())
        pos = p
    }

    fun byte(): Int {
        need(1)
        return buf[pos++].toInt() and 0xff
    }

    private fun uint(bytes: Int): Long {
        align(bytes)
        need(bytes.toLong())
        var v = 0L
        for (k in 0 until bytes) {
            val b = buf[pos + k].toLong() and 0xff
            v = if (little) v or (b shl (8 * k)) else (v shl 8) or b
        }
        pos += bytes
        return v
    }

    fun u32(): Long = uint(4)

    private fun str(len: Long): String {
        need(len + 1)
        val s = String(buf, pos, len.toInt(), Charsets.UTF_8)
        pos += len.toInt() + 1
        return s
    }

    fun value(type: String): Any? {
        if (++depth > 64) throw DBusException("nesting too deep")
        try {
            return when (type[0]) {
                'y' -> byte()
                'b' -> u32() != 0L
                'n' -> uint(2).toInt().toShort().toInt()
                'q' -> uint(2).toInt()
                'i', 'h' -> u32().toInt()
                'u' -> u32()
                'x', 't' -> uint(8)
                'd' -> java.lang.Double.longBitsToDouble(uint(8))
                's', 'o' -> str(u32())
                'g' -> str(byte().toLong())
                'v' -> {
                    val sig = str(byte().toLong())
                    if (DBusSig.split(sig).size != 1) throw DBusException("bad variant signature '$sig'")
                    Variant(sig, value(sig))
                }
                'a' -> array(type.substring(1))
                '(' -> {
                    align(8)
                    DBusSig.split(type.substring(1, type.length - 1)).map { value(it) }
                }
                else -> throw DBusException("cannot read '$type'")
            }
        } finally {
            depth--
        }
    }

    private fun array(elem: String): Any {
        val len = u32()
        align(DBusSig.align(elem[0]))
        need(len)
        val stop = pos + len.toInt()
        if (elem == "y") {
            val out = buf.copyOfRange(pos, stop)
            pos = stop
            return out
        }
        if (elem[0] == '{') {
            val (kt, vt) = DBusSig.entry(elem)
            val map = LinkedHashMap<Any?, Any?>()
            while (pos < stop) {
                align(8)
                val k = value(kt)
                map[k] = value(vt)
            }
            if (pos != stop) throw DBusException("dict overrun")
            return map
        }
        val list = ArrayList<Any?>()
        while (pos < stop) list += value(elem)
        if (pos != stop) throw DBusException("array overrun")
        return list
    }
}

class DBusMessage(
    val type: Int,
    val path: String? = null,
    val iface: String? = null,
    val member: String? = null,
    val signature: String = "",
    val body: List<Any?> = emptyList(),
    val destination: String? = null,
    val sender: String? = null,
    val replySerial: Long? = null,
    val errorName: String? = null,
    val flags: Int = 0,
    val serial: Long = 0,
    /** Descriptors sent along; `h` values in [body] are indexes into this. */
    val fds: List<FileDescriptor> = emptyList(),
) {
    val noReplyExpected: Boolean get() = flags and FLAG_NO_REPLY_EXPECTED != 0

    fun encode(serial: Long): ByteArray {
        val bodyBytes = DBusWriter().apply { write(signature, body) }.toByteArray()
        val fields = ArrayList<Any?>()
        fun field(code: Int, sig: String, v: Any?) {
            if (v != null) fields.add(listOf(code, Variant(sig, v)))
        }
        field(F_PATH, "o", path)
        field(F_INTERFACE, "s", iface)
        field(F_MEMBER, "s", member)
        field(F_ERROR_NAME, "s", errorName)
        field(F_REPLY_SERIAL, "u", replySerial)
        field(F_DESTINATION, "s", destination)
        field(F_SENDER, "s", sender)
        if (signature.isNotEmpty()) field(F_SIGNATURE, "g", signature)
        if (fds.isNotEmpty()) field(F_UNIX_FDS, "u", fds.size.toLong())
        val w = DBusWriter()
        w.byte('l'.code)
        w.byte(type)
        w.byte(flags)
        w.byte(1)
        w.u32(bodyBytes.size.toLong())
        w.u32(serial)
        w.value("a(yv)", fields)
        // The body starts 8-aligned, so it was marshalled on its own.
        w.pad(8)
        w.bytes(bodyBytes)
        return w.toByteArray()
    }

    override fun toString(): String =
        "DBusMessage(type=$type, path=$path, iface=$iface, member=$member, error=$errorName, sig=$signature)"

    companion object {
        const val METHOD_CALL = 1
        const val METHOD_RETURN = 2
        const val ERROR = 3
        const val SIGNAL = 4
        const val FLAG_NO_REPLY_EXPECTED = 1
        /** The spec allows 128 MiB; nothing here comes close. */
        const val MAX_LENGTH = 64L shl 20

        private const val F_PATH = 1
        private const val F_INTERFACE = 2
        private const val F_MEMBER = 3
        private const val F_ERROR_NAME = 4
        private const val F_REPLY_SERIAL = 5
        private const val F_DESTINATION = 6
        private const val F_SENDER = 7
        private const val F_SIGNATURE = 8
        private const val F_UNIX_FDS = 9

        private fun little(first: Byte): Boolean = when (first.toInt().toChar()) {
            'l' -> true
            'B' -> false
            else -> throw DBusException("bad endianness byte $first")
        }

        /** Length of the whole message, from its first 16 bytes. */
        fun length(head: ByteArray): Long {
            val r = DBusReader(head, 4, 16, little(head[0]))
            val bodyLen = r.u32()
            r.u32()
            val fieldsLen = r.u32()
            val headerEnd = (16 + fieldsLen + 7) / 8 * 8
            return headerEnd + bodyLen
        }

        fun decode(bytes: ByteArray): DBusMessage {
            if (bytes.size < 16) throw DBusException("message truncated")
            val little = little(bytes[0])
            val r = DBusReader(bytes, 1, bytes.size, little)
            val type = r.byte()
            val flags = r.byte()
            if (r.byte() != 1) throw DBusException("unknown protocol version")
            val bodyLen = r.u32()
            val serial = r.u32()
            val fields = HashMap<Int, Any?>()
            for (f in r.value("a(yv)") as List<*>) {
                val pair = f as List<*>
                fields[pair[0] as Int] = (pair[1] as Variant).value
            }
            r.align(8)
            if (r.pos + bodyLen != bytes.size.toLong()) throw DBusException("body length mismatch")
            val sig = fields[F_SIGNATURE] as? String ?: ""
            val body = DBusReader(bytes, r.pos, bytes.size, little).read(sig)
            return DBusMessage(
                type = type,
                path = fields[F_PATH] as? String,
                iface = fields[F_INTERFACE] as? String,
                member = fields[F_MEMBER] as? String,
                signature = sig,
                body = body,
                destination = fields[F_DESTINATION] as? String,
                sender = fields[F_SENDER] as? String,
                replySerial = fields[F_REPLY_SERIAL] as? Long,
                errorName = fields[F_ERROR_NAME] as? String,
                flags = flags,
                serial = serial,
            )
        }
    }
}

/**
 * One client connection to a bus. A reader thread routes replies to
 * waiting [call]s and hands everything else to [handler] on a single
 * dispatch thread, so handlers may make blocking calls themselves.
 */
class DBusConnection private constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
    private val name: String,
    /** Attaches descriptors to what is written to [output] from now on, an
     *  empty list detaches them; null if the transport can't carry any. */
    private val attachFds: ((List<FileDescriptor>) -> Unit)?,
) : Closeable {
    private val serials = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, LinkedBlockingQueue<DBusMessage>>()
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "$name-dispatch").apply { isDaemon = true }
    }

    @Volatile var uniqueName: String = ""
        private set

    /** Method calls and signals addressed to us. Dispatch thread. */
    @Volatile var handler: ((DBusMessage) -> Unit)? = null

    /** The connection is gone. Dispatch thread, once. */
    @Volatile var onClosed: (() -> Unit)? = null

    /** Called for a message that couldn't be decoded or handled. */
    @Volatile var onError: ((Throwable) -> Unit)? = null

    val isOpen: Boolean get() = !closed.get()

    /** The bus takes descriptors from us. */
    var canSendFds = false
        private set

    private fun auth(uids: List<Long>) {
        output.write(0)
        for (uid in uids) {
            val hex = uid.toString().toByteArray().joinToString("") { "%02x".format(it) }
            output.write("AUTH EXTERNAL $hex\r\n".toByteArray())
            output.flush()
            val line = readAuthLine()
            if (line.startsWith("OK ")) {
                if (attachFds != null) {
                    output.write("NEGOTIATE_UNIX_FD\r\n".toByteArray())
                    output.flush()
                    canSendFds = readAuthLine().startsWith("AGREE_UNIX_FD")
                }
                output.write("BEGIN\r\n".toByteArray())
                output.flush()
                return
            }
            if (!line.startsWith("REJECTED")) throw DBusException("auth: unexpected '$line'")
        }
        throw DBusException("auth: rejected")
    }

    private fun readAuthLine(): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("bus closed during auth")
            if (b == '\n'.code) break
            if (sb.length > 512) throw DBusException("auth: line too long")
            sb.append(b.toChar())
        }
        return sb.toString().trimEnd('\r')
    }

    private fun readLoop() {
        val ins = DataInputStream(BufferedInputStream(input, 64 * 1024))
        try {
            val head = ByteArray(16)
            while (true) {
                ins.readFully(head)
                val len = DBusMessage.length(head)
                if (len < 16 || len > DBusMessage.MAX_LENGTH) throw DBusException("message length $len")
                val bytes = head.copyOf(len.toInt())
                ins.readFully(bytes, 16, len.toInt() - 16)
                val msg = try {
                    DBusMessage.decode(bytes)
                } catch (e: DBusException) {
                    // Framing held, so the stream is still in sync: skip it.
                    onError?.invoke(e)
                    continue
                }
                route(msg)
            }
        } catch (_: EOFException) {
        } catch (t: Throwable) {
            if (isOpen) onError?.invoke(t)
        } finally {
            close()
        }
    }

    private fun route(msg: DBusMessage) {
        val rs = msg.replySerial
        if ((msg.type == DBusMessage.METHOD_RETURN || msg.type == DBusMessage.ERROR) && rs != null) {
            pending.remove(rs)?.offer(msg)
            return
        }
        if (msg.type != DBusMessage.METHOD_CALL && msg.type != DBusMessage.SIGNAL) return
        runCatching {
            dispatcher.execute {
                try {
                    handler?.invoke(msg)
                } catch (t: Throwable) {
                    onError?.invoke(t)
                }
            }
        }
    }

    private fun write(bytes: ByteArray, fds: List<FileDescriptor> = emptyList()) {
        try {
            synchronized(writeLock) {
                if (fds.isNotEmpty()) attachFds?.invoke(fds)
                try {
                    output.write(bytes)
                    output.flush()
                } finally {
                    // LocalSocket would send them again with the next
                    // message, when they are closed.
                    if (fds.isNotEmpty()) attachFds?.invoke(emptyList())
                }
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /** Send [msg] with a fresh serial; returns the serial. */
    fun send(msg: DBusMessage): Long {
        if (msg.fds.isNotEmpty() && !canSendFds) throw DBusException("the bus takes no file descriptors")
        val serial = serials.incrementAndGet()
        write(msg.encode(serial), msg.fds)
        return serial
    }

    /** Call a method and wait for its reply body. Errors throw [DBusException]. */
    fun call(
        destination: String,
        path: String,
        iface: String,
        member: String,
        signature: String = "",
        body: List<Any?> = emptyList(),
        timeoutMs: Long = 5_000,
    ): List<Any?> {
        val queue = LinkedBlockingQueue<DBusMessage>(1)
        val serial = serials.incrementAndGet()
        pending[serial] = queue
        try {
            if (!isOpen) throw DBusException("disconnected")
            write(
                DBusMessage(
                    DBusMessage.METHOD_CALL, path, iface, member, signature, body, destination = destination,
                ).encode(serial),
            )
            val reply = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw DBusException("$member timed out")
            if (reply.type == DBusMessage.ERROR) {
                throw DBusException("${reply.errorName}: ${reply.body.firstOrNull() ?: ""}", reply.errorName)
            }
            return reply.body
        } finally {
            pending.remove(serial)
        }
    }

    fun reply(
        call: DBusMessage,
        signature: String = "",
        body: List<Any?> = emptyList(),
        fds: List<FileDescriptor> = emptyList(),
    ) {
        if (call.noReplyExpected) return
        send(
            DBusMessage(
                DBusMessage.METHOD_RETURN, signature = signature, body = body,
                destination = call.sender, replySerial = call.serial, fds = fds,
            ),
        )
    }

    fun error(call: DBusMessage, errorName: String, text: String) {
        if (call.noReplyExpected) return
        send(
            DBusMessage(
                DBusMessage.ERROR, signature = "s", body = listOf(text), errorName = errorName,
                destination = call.sender, replySerial = call.serial,
            ),
        )
    }

    fun signal(
        path: String,
        iface: String,
        member: String,
        signature: String,
        body: List<Any?>,
        destination: String? = null,
    ) {
        send(DBusMessage(DBusMessage.SIGNAL, path, iface, member, signature, body, destination = destination))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { closeTransport() }
        val gone = DBusMessage(
            DBusMessage.ERROR, errorName = DISCONNECTED, signature = "s", body = listOf("disconnected"),
        )
        for (q in pending.values) q.offer(gone)
        runCatching {
            dispatcher.execute { onClosed?.invoke() }
            dispatcher.shutdown()
        }
    }

    companion object {
        const val BUS = "org.freedesktop.DBus"
        const val BUS_PATH = "/org/freedesktop/DBus"
        const val DISCONNECTED = "org.freedesktop.DBus.Error.Disconnected"

        /**
         * Authenticate (EXTERNAL, trying each of [uids] in turn), start
         * reading and say Hello. [close] must unblock a pending read.
         */
        fun open(
            input: InputStream,
            output: OutputStream,
            close: () -> Unit,
            uids: List<Long>,
            name: String = "dbus",
            timeoutMs: Long = 5_000,
            attachFds: ((List<FileDescriptor>) -> Unit)? = null,
        ): DBusConnection {
            val c = DBusConnection(input, output, close, name, attachFds)
            try {
                c.auth(uids)
                thread(name = "$name-read", isDaemon = true) { c.readLoop() }
                c.uniqueName = c.call(BUS, BUS_PATH, BUS, "Hello", timeoutMs = timeoutMs)[0] as String
            } catch (t: Throwable) {
                c.close()
                throw t
            }
            return c
        }
    }
}
