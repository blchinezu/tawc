package me.phie.tawc.install

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DownloaderTest {
    private val dir: File = Files.createTempDirectory("downloader").toFile()
    private val body = ByteArray(300_000) { it.toByte() }
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    private val url = "http://127.0.0.1:${server.localPort}/f"

    /** Counted down once half the body is out; the rest waits for [goOn]. */
    private val half = CountDownLatch(1)
    private val goOn = CountDownLatch(1)

    /** Bytes the server really sends of the [body] it announces. */
    private var sent = body.size

    /** The server's name for this version of the file; none: no ranges. */
    @Volatile private var tag: String? = null

    /** How many answers to a GET end after 100 000 bytes. */
    private val breaks = AtomicInteger()

    /** The first byte each GET was answered with. */
    private val starts = Collections.synchronizedList(ArrayList<Int>())
    private val quick = List(3) { 20L }

    @After
    fun tearDown() {
        goOn.countDown()
        server.close()
        dir.deleteRecursively()
    }

    private fun serve(stall: Boolean) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: return@thread
            thread(isDaemon = true) {
                runCatching {
                    s.use {
                        val request = s.getInputStream().bufferedReader()
                        val get = request.readLine().startsWith("GET")
                        val headers = generateSequence { request.readLine().ifEmpty { null } }
                            .associate { it.substringBefore(": ").lowercase() to it.substringAfter(": ") }
                        val out = s.getOutputStream()
                        val etag = tag
                        if (etag != null) {
                            val asked = headers["range"]?.takeIf { headers["if-range"] == etag }
                            val from = asked?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                            out.write(
                                (
                                    (if (asked != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-${body.size - 1}/${body.size}\r\n" else "HTTP/1.1 200 OK\r\n") +
                                        "ETag: $etag\r\nContent-Length: ${body.size - from}\r\nConnection: close\r\n\r\n"
                                    ).toByteArray(),
                            )
                            if (!get) return@use
                            starts += from
                            val n = if (breaks.getAndDecrement() > 0) 100_000 else body.size - from
                            out.write(body, from, minOf(n, body.size - from))
                            return@use
                        }
                        out.write(
                            "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(),
                        )
                        if (!get) return@use
                        out.write(body, 0, body.size / 2)
                        out.flush()
                        half.countDown()
                        if (stall) goOn.await()
                        out.write(body, body.size / 2, sent - body.size / 2)
                    }
                }
            }
        }
    }

    @Test
    fun downloadsAndReportsOnTheCallingThread() {
        serve(stall = false)
        val dest = File(dir, "f")
        val seen = ArrayList<Pair<Long, Long?>>()
        val threads = HashSet<Thread>()
        Downloader.download(url, dest) { read, total ->
            seen += read to total
            threads += Thread.currentThread()
        }
        assertArrayEquals(body, dest.readBytes())
        assertEquals(body.size.toLong() to body.size.toLong(), seen.last())
        assertEquals(setOf(Thread.currentThread()), threads)
        assertFalse(File(dir, "f.part").exists())
    }

    @Test
    fun aShortBodyIsNotKept() {
        sent = body.size - 10
        serve(stall = false)
        val dest = File(dir, "f")
        try {
            Downloader.download(url, dest, quick)
            fail("a truncated download passed")
        } catch (_: IOException) {
        }
        assertFalse(dest.exists())
    }

    @Test
    fun aBrokenDownloadGoesOnWhereItStopped() {
        tag = "\"one\""
        breaks.set(2)
        serve(stall = false)
        val dest = File(dir, "f")
        var broken = 0
        var last = 0L
        Downloader.download(url, dest, quick, onBroken = { broken++ }) { read, _ ->
            assertTrue("$read after $last", read >= last)
            last = read
        }
        assertArrayEquals(body, dest.readBytes())
        assertEquals(listOf(0, 100_000, 200_000), starts)
        assertTrue("$broken", broken in 1..2)
        assertEquals(listOf("f"), dir.list()!!.toList())
    }

    @Test
    fun aLaterDownloadGoesOnToo() {
        tag = "\"one\""
        breaks.set(1)
        serve(stall = false)
        val dest = File(dir, "f")
        try {
            Downloader.download(url, dest, emptyList())
            fail("a broken download passed")
        } catch (_: IOException) {
        }
        assertFalse(dest.exists())
        Downloader.download(url, dest, emptyList())
        assertArrayEquals(body, dest.readBytes())
        assertEquals(listOf(0, 100_000), starts)
    }

    @Test
    fun anotherVersionOfTheFileStartsFromZero() {
        tag = "\"new\""
        serve(stall = false)
        val dest = File(dir, "f")
        File(dir, "f.part").writeBytes(ByteArray(50_000) { 1 })
        File(dir, "f.part.id").writeText("\"old\"")
        Downloader.download(url, dest, quick)
        assertArrayEquals(body, dest.readBytes())
        assertEquals(listOf(0), starts)
    }

    @Test
    fun aPartWithoutANameOrACompleteOneIsHandled() {
        tag = "\"one\""
        serve(stall = false)
        val dest = File(dir, "f")
        File(dir, "f.part").writeBytes(ByteArray(50_000) { 1 })
        Downloader.download(url, dest, quick)
        assertArrayEquals(body, dest.readBytes())
        // Killed right before the rename.
        dest.renameTo(File(dir, "f.part"))
        File(dir, "f.part.id").writeText("\"one\"")
        Downloader.download(url, dest, quick)
        assertArrayEquals(body, dest.readBytes())
        assertEquals(listOf(0, body.size - 1), starts)
    }

    @Test
    fun withoutANetworkItFailsAtOnce() {
        server.close()
        val before = System.nanoTime()
        try {
            Downloader.download(url, File(dir, "f"), listOf(60_000))
            fail("no server, no error")
        } catch (_: IOException) {
        }
        assertTrue(System.nanoTime() - before < 5_000_000_000)
    }

    @Test
    fun aCancelDoesNotWaitForAStalledServer() {
        serve(stall = true)
        val dest = File(dir, "f")
        var thrown: Throwable? = null
        var stillInterrupted = false
        val job = thread {
            try {
                Downloader.download(url, dest)
            } catch (t: Throwable) {
                thrown = t
                stillInterrupted = Thread.currentThread().isInterrupted
            }
        }
        assertTrue(half.await(10, TimeUnit.SECONDS))
        job.interrupt()
        job.join(3_000)
        assertFalse("still waiting for the server", job.isAlive)
        assertTrue("$thrown", thrown is InterruptedIOException)
        assertTrue(stillInterrupted)
        // The rest arriving late must not turn into a file.
        goOn.countDown()
        Thread.sleep(500)
        assertFalse(dest.exists())
    }
}
