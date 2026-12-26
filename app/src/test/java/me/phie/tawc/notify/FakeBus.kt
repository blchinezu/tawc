package me.phie.tawc.notify

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A bus on a loopback socket: it answers the bus's own methods and lets
 * the test act as a client.
 */
internal class FakeBus(private val acceptUid: String = "0") {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private lateinit var socket: Socket
    private lateinit var out: OutputStream
    /** Names on the bus besides the server's, and who has them. */
    val names = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var serial = 1000L
    /** Messages from the server that aren't for the bus itself. */
    val received = LinkedBlockingQueue<DBusMessage>()
    val busCalls = LinkedBlockingQueue<DBusMessage>()

    fun connectClient(): Socket = Socket(InetAddress.getLoopbackAddress(), listener.localPort)

    fun serve() = thread(isDaemon = true) {
        socket = listener.accept()
        out = socket.getOutputStream()
        val ins = DataInputStream(socket.getInputStream())
        check(ins.read() == 0)
        while (true) {
            val line = readLine(ins)
            if (line == "BEGIN") break
            if (line == "NEGOTIATE_UNIX_FD") {
                out.write("AGREE_UNIX_FD\r\n".toByteArray())
                continue
            }
            val uid = line.removePrefix("AUTH EXTERNAL ").chunked(2).map { it.toInt(16).toChar() }.joinToString("")
            out.write((if (uid == acceptUid) "OK 0123456789abcdef\r\n" else "REJECTED EXTERNAL\r\n").toByteArray())
        }
        try {
            val head = ByteArray(16)
            while (true) {
                ins.readFully(head)
                val bytes = head.copyOf(DBusMessage.length(head).toInt())
                ins.readFully(bytes, 16, bytes.size - 16)
                val msg = DBusMessage.decode(bytes)
                if (msg.destination == DBusConnection.BUS) answerBus(msg) else received.offer(msg)
            }
        } catch (_: Exception) {
        }
    }

    private fun readLine(ins: DataInputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == '\n'.code || b < 0) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun answerBus(call: DBusMessage) {
        busCalls.offer(call)
        val (sig, body) = when (call.member) {
            "Hello" -> "s" to listOf(":1.1")
            "RequestName" -> "u" to listOf(1L)
            "GetConnectionUnixProcessID" -> "u" to listOf(4242L)
            "ListNames" -> "as" to listOf(names.keys.toList())
            "GetNameOwner" -> "s" to listOf(names[call.body[0]] ?: "")
            else -> "" to emptyList()
        }
        send(DBusMessage(DBusMessage.METHOD_RETURN, signature = sig, body = body, replySerial = call.serial,
            destination = ":1.1", sender = DBusConnection.BUS))
    }

    @Synchronized
    fun send(msg: DBusMessage): Long {
        val s = ++serial
        out.write(msg.encode(s))
        out.flush()
        return s
    }

    /** Call the server as client [sender] and return its reply. */
    fun call(member: String, sig: String = "", body: List<Any?> = emptyList(), sender: String = ":1.9",
             path: String = NotificationServer.PATH, iface: String? = NotificationServer.IFACE): DBusMessage {
        val s = send(DBusMessage(DBusMessage.METHOD_CALL, path, iface, member, sig, body,
            destination = NotificationServer.NAME, sender = sender))
        while (true) {
            val m = received.poll(5, TimeUnit.SECONDS) ?: error("no reply to $member")
            if (m.replySerial == s) return m
        }
    }

    fun nextSignal(): DBusMessage {
        while (true) {
            val m = received.poll(5, TimeUnit.SECONDS) ?: error("no signal")
            if (m.type == DBusMessage.SIGNAL) return m
        }
    }

    fun close() {
        runCatching { socket.close() }
        runCatching { listener.close() }
    }
}
