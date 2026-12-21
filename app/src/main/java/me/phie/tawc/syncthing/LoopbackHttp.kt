package me.phie.tawc.syncthing

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A plain HTTP/1.0 client for Syncthing's API on loopback. Raw sockets on
 * purpose: the app's network security config forbids cleartext HTTP
 * everywhere (bootstrap integrity, notes/installation.md), and a loopback
 * carve-out there is not worth weakening that file for three requests.
 * HTTP/1.0 keeps the reply simple: no chunking, the server closes.
 */
internal object LoopbackHttp {

    class Response(val status: Int, val body: String)

    private const val MAX_RESPONSE = 256 * 1024

    /** Throws [IOException] when nothing listens or the reply is unreadable. */
    fun request(
        gui: SyncthingConfig.Gui,
        method: String,
        path: String,
        apiKey: String? = null,
        timeoutMs: Int = 3000,
    ): Response = request(gui.host, gui.port, gui.hostHeader, method, path, apiKey, timeoutMs)

    fun request(
        host: String,
        port: Int,
        hostHeader: String,
        method: String,
        path: String,
        apiKey: String?,
        timeoutMs: Int,
    ): Response {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.soTimeout = timeoutMs
            val head = buildString {
                append("$method $path HTTP/1.0\r\n")
                append("Host: $hostHeader\r\n")
                if (apiKey != null) append("X-API-Key: $apiKey\r\n")
                if (method == "POST") append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            s.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            val input = s.getInputStream()
            while (out.size() < MAX_RESPONSE) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return parse(out.toString(Charsets.UTF_8.name()))
        }
    }

    internal fun parse(raw: String): Response {
        val statusLine = raw.substringBefore("\r\n")
        val status = Regex("""^HTTP/1\.[01] (\d{3})""").find(statusLine)?.groupValues?.get(1)?.toInt()
            ?: throw IOException("not an HTTP reply")
        val body = raw.substringAfter("\r\n\r\n", "")
        return Response(status, body)
    }
}
