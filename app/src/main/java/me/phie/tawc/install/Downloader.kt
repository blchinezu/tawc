package me.phie.tawc.install

import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Tiny HTTP downloader. Streams to disk, reports progress a few times a
 * second, follows redirects manually so we can switch between HTTP and
 * HTTPS cleanly.
 *
 * No resume via Range header: a download that breaks starts again from
 * zero (about 50 MB for Debian, 830 MB for Arch Linux ARM).
 */
object Downloader {
    private const val TAG = "tawc-install"
    private const val MAX_REDIRECTS = 5
    private const val CHUNK_BYTES = 64 * 1024
    private const val PROGRESS_MS = 250L

    /** What [download] and its network thread share. */
    private class State {
        @Volatile var read = 0L
        @Volatile var total: Long? = null
        @Volatile var conn: HttpURLConnection? = null
        @Volatile var cancelled = false

        fun check() {
            if (cancelled) throw InterruptedIOException("download cancelled")
        }
    }

    /**
     * Download [url] to [dest]. If [dest] already exists and has the
     * matching size advertised by the server, the download is skipped.
     *
     * An interrupt gives up at once. Nothing interrupts a blocked socket
     * read (5 minutes on a stalled server), so the network part has a
     * thread of its own, which then ends without touching [dest].
     *
     * @param onProgress called with (bytesRead, totalBytes-or-null), on
     *   the calling thread.
     */
    fun download(
        url: String,
        dest: File,
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
    ) {
        val state = State()
        var failure: Throwable? = null
        val worker = thread(name = "tawc-download", isDaemon = true) {
            try {
                fetch(url, dest, state)
            } catch (t: Throwable) {
                failure = t
            }
        }
        var reported = 0L
        try {
            do {
                worker.join(PROGRESS_MS)
                // Before reading the count, so the last one is reported too.
                val running = worker.isAlive
                val read = state.read
                if (read != reported) onProgress(read, state.total)
                reported = read
            } while (running)
        } catch (_: InterruptedException) {
            state.cancelled = true
            // Closes the socket. Elsewhere, as it could wait for the read.
            thread(isDaemon = true) { runCatching { state.conn?.disconnect() } }
            Thread.currentThread().interrupt()
            throw InterruptedIOException("download cancelled")
        }
        failure?.let { throw it }
    }

    private fun fetch(url: String, dest: File, state: State) {
        val (resolvedUrl, contentLength) = try {
            head(url, state)
        } catch (e: java.io.IOException) {
            // HEAD failed (likely DNS / network). If we already have a
            // non-empty cache, trust it — the integrity layer
            // ([SignatureVerifier.verify]) catches a corrupt file.
            // Without this fallback an offline retry of an
            // already-downloaded bootstrap aborts here.
            if (dest.exists() && dest.length() > 0) {
                Log.d(TAG, "Cached (HEAD failed: ${e.message}): ${dest.name} (${dest.length()} bytes)")
                state.read = dest.length()
                return
            }
            throw e
        }

        if (dest.exists() && contentLength != null && dest.length() == contentLength) {
            Log.d(TAG, "Cached: ${dest.name} (${dest.length()} bytes)")
            state.total = contentLength
            state.read = dest.length()
            return
        }

        // Caller (BootstrapCache) owns the parent dir lifecycle and has
        // already mkdir'd by the time we're here.
        val tmp = File(dest.parentFile, dest.name + ".part")

        val conn = (URL(resolvedUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 300_000
            instanceFollowRedirects = true
        }
        state.conn = conn

        try {
            state.check()
            val total = contentLength ?: conn.contentLengthLong.takeIf { it > 0 }
            // For the truncation check below, the GET's own header is
            // authoritative for the stream we actually read — a redirect
            // can serve a different representation than the HEAD probe.
            val expectedBytes = conn.contentLengthLong.takeIf { it > 0 } ?: total
            state.total = total
            var read = 0L
            conn.inputStream.use { input ->
                state.check()
                tmp.delete()
                tmp.outputStream().use { out ->
                    val buf = ByteArray(CHUNK_BYTES)
                    while (true) {
                        val n = input.read(buf)
                        state.check()
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        state.read = read
                    }
                }
            }
            // A server closing the connection early looks identical to
            // EOF, and renaming a short body into the cache would let
            // later runs (and the HEAD-failed offline path above) treat
            // it as complete. The integrity layer catches this today for
            // every shipping distro, but keep truncation impossible to
            // cache by mechanism, not policy.
            if (expectedBytes != null && read != expectedBytes) {
                throw IOException("Truncated download: got $read of $expectedBytes bytes for $url")
            }
        } finally {
            conn.disconnect()
        }

        state.check()
        if (!tmp.renameTo(dest)) {
            throw IOException("Failed to rename ${tmp.path} -> ${dest.path}")
        }
    }

    /**
     * HEAD the URL to learn the final URL (after redirects) and content
     * length. Falls through gracefully if HEAD isn't supported.
     */
    private fun head(initialUrl: String, state: State): Pair<String, Long?> {
        var url = initialUrl
        repeat(MAX_REDIRECTS) {
            state.check()
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = false
            }
            state.conn = conn
            try {
                val code = conn.responseCode
                when (code) {
                    in 300..399 -> {
                        val loc = conn.getHeaderField("Location")
                            ?: throw IOException("Redirect without Location header")
                        url = if (loc.startsWith("http")) loc else URL(URL(url), loc).toString()
                    }
                    in 200..299 -> {
                        val len = conn.contentLengthLong.takeIf { it > 0 }
                        return url to len
                    }
                    else -> throw IOException("HEAD $url returned HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many redirects following $initialUrl")
    }
}
