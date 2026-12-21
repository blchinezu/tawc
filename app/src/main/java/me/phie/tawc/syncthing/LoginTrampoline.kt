package me.phie.tawc.syncthing

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * A one-time link that logs a browser in to Syncthing's web GUI
 * (notes/syncthing.md, "Opening the page").
 *
 * Syncthing's login tokens last 10 s, too short for a browser that still
 * has to start. So the browser gets this link instead: a loopback port
 * and an unguessable path, open for [WINDOW_MS]. Only when the browser
 * asks for it is a token fetched ([mint]), and the answer is a redirect
 * to the GUI with it. Asked again, it redirects to the plain GUI; any
 * other path gets a 404. Other apps share the loopback, but not the path:
 * it reaches only the browser's command line or Android's VIEW intent.
 */
internal class LoginTrampoline private constructor(
    private val server: ServerSocket,
    private val secret: String,
    private val baseUrl: String,
    private val mint: () -> String?,
    private val windowMs: Long,
) {
    val url: String get() = "http://127.0.0.1:${server.localPort}/$secret"

    @Volatile
    private var used = false

    private fun serve() {
        val deadline = System.currentTimeMillis() + windowMs
        server.use {
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return
                server.soTimeout = left.toInt().coerceAtLeast(1)
                val client = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    return
                } catch (_: Exception) {
                    return
                }
                client.use { runCatching { answer(it) } }
            }
        }
    }

    private fun answer(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val path = requestPath(readHead(client)) ?: return
        val reply = if (path.substringBefore('?') == "/$secret") {
            val first = synchronized(this) { !used.also { used = true } }
            val token = if (first) mint()?.takeIf { TOKEN.matches(it) } else null
            redirect(if (token != null) "$baseUrl?token=$token" else baseUrl)
        } else {
            NOT_FOUND
        }
        client.getOutputStream().apply {
            write(reply.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
    }

    private fun readHead(client: Socket): String {
        val out = ByteArrayOutputStream()
        val input = client.getInputStream()
        val buf = ByteArray(1024)
        while (out.size() < MAX_HEAD) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.toString(Charsets.ISO_8859_1.name()).contains("\r\n\r\n")) break
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    companion object {
        /** Long enough for a browser that has to start first. */
        const val WINDOW_MS = 120_000L
        private const val READ_TIMEOUT_MS = 5_000
        private const val MAX_HEAD = 8 * 1024
        private val TOKEN = Regex("""[A-Za-z0-9_\-]{8,256}""")
        private const val NOT_FOUND =
            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

        /** Opens the link and serves it on a daemon thread; returns its URL. */
        fun open(baseUrl: String, windowMs: Long = WINDOW_MS, mint: () -> String?): String {
            val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val t = LoginTrampoline(server, newSecret(), baseUrl, mint, windowMs)
            thread(name = "tawc-syncthing-login", isDaemon = true) { t.serve() }
            return t.url
        }

        internal fun requestPath(head: String): String? {
            val parts = head.substringBefore("\r\n").split(' ')
            if (parts.size < 3 || parts[0] != "GET") return null
            return parts[1].takeIf { it.startsWith("/") }
        }

        internal fun redirect(location: String): String =
            "HTTP/1.1 302 Found\r\nLocation: $location\r\nCache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

        private fun newSecret(): String {
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
