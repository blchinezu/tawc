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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
                        while (request.readLine().isNotEmpty()) Unit
                        val out = s.getOutputStream()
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
            Downloader.download(url, dest)
            fail("a truncated download passed")
        } catch (_: IOException) {
        }
        assertFalse(dest.exists())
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
