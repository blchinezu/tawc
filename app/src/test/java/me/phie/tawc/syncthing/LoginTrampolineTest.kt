package me.phie.tawc.syncthing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LoginTrampolineTest {
    private fun get(url: String): Pair<Int, String?> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 2000
        c.readTimeout = 2000
        return try {
            c.responseCode to c.getHeaderField("Location")
        } finally {
            c.disconnect()
        }
    }

    @Test
    fun firstVisitGetsTheTokenLaterOnesThePlainPage() {
        val mints = AtomicInteger()
        val url = LoginTrampoline.open("http://127.0.0.1:8384/", windowMs = 10_000) {
            mints.incrementAndGet()
            "Tok3n_abc-DEF"
        }
        assertEquals(302 to "http://127.0.0.1:8384/?token=Tok3n_abc-DEF", get(url))
        assertEquals(302 to "http://127.0.0.1:8384/", get(url))
        assertEquals(1, mints.get())
    }

    @Test
    fun otherPathsAreNotFound() {
        val url = LoginTrampoline.open("http://127.0.0.1:8384/", windowMs = 10_000) { "token123" }
        val wrong = url.substringBeforeLast('/') + "/guess"
        assertEquals(404, get(wrong).first)
        // The guess didn't use up the link.
        assertEquals(302 to "http://127.0.0.1:8384/?token=token123", get(url))
    }

    @Test
    fun noTokenOrAStrangeOneOpensThePlainPage() {
        val none = LoginTrampoline.open("http://127.0.0.1:8384/", windowMs = 10_000) { null }
        assertEquals(302 to "http://127.0.0.1:8384/", get(none))
        val strange = LoginTrampoline.open("http://127.0.0.1:8384/", windowMs = 10_000) { "x\r\nSet-Cookie: a=b" }
        assertEquals(302 to "http://127.0.0.1:8384/", get(strange))
    }

    @Test
    fun requestPathParsing() {
        assertEquals("/abc?x=1", LoginTrampoline.requestPath("GET /abc?x=1 HTTP/1.1\r\nHost: x\r\n\r\n"))
        assertNull(LoginTrampoline.requestPath("POST /abc HTTP/1.1\r\n\r\n"))
        assertNull(LoginTrampoline.requestPath("garbage"))
    }

    @Test
    fun loopbackHttpReadsStatusAndBody() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val seen = StringBuilder()
        thread(isDaemon = true) {
            server.accept().use { s ->
                val head = s.getInputStream().bufferedReader().let { r ->
                    generateSequence { r.readLine() }.takeWhile { it.isNotEmpty() }.joinToString("\n")
                }
                seen.append(head)
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"token\": \"abc\"}".toByteArray())
            }
            server.close()
        }
        val gui = SyncthingConfig.Gui("127.0.0.1", server.localPort, "key1", true, false)
        val r = LoopbackHttp.request(gui, "POST", "/rest/auth/logintoken", "key1")
        assertEquals(200, r.status)
        assertEquals("{\"token\": \"abc\"}", r.body)
        val head = seen.toString()
        assertEquals(true, head.startsWith("POST /rest/auth/logintoken HTTP/1.0"))
        assertEquals(true, head.contains("X-API-Key: key1"))
        assertEquals(true, head.contains("Host: 127.0.0.1:${server.localPort}"))
    }
}
