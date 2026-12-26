package me.phie.tawc.install

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Tiny HTTP downloader. Streams to disk, reports progress a few times a
 * second, follows redirects manually so we can switch between HTTP and
 * HTTPS cleanly.
 *
 * A download that breaks (830 MB for Arch Linux ARM) goes on where it
 * stopped: at once a few times, and in a later call, which finds the bytes
 * in `<dest>.part` and the server's name for that version of the file in
 * `<dest>.part.id`. Without such a name it starts from zero.
 */
object Downloader {
    private const val TAG = "tawc-install"
    private const val MAX_REDIRECTS = 5
    private const val CHUNK_BYTES = 64 * 1024
    private const val PROGRESS_MS = 250L
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private val CONTENT_RANGE = Regex("""bytes (\d+)-\d+/(\d+|\*)""")

    /** What a download in progress adds to the file's name. */
    const val PART = ".part"
    const val PART_ID = ".part.id"

    /** Pauses before each new try, in ms: two minutes without a byte in all. */
    private val PAUSES = listOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 30_000L, 30_000L)

    /** A failure that another try won't change. */
    private class Final(message: String?, cause: Throwable? = null) : IOException(message, cause)

    /** What [download] and its network thread share. */
    private class State {
        @Volatile var read = 0L
        @Volatile var total: Long? = null
        @Volatile var conn: HttpURLConnection? = null
        @Volatile var cancelled = false

        /** How far this call's own bytes reached; [read] counts older ones too. */
        @Volatile var arrived = 0L

        /** Why the last try ended, until the caller has heard of it. */
        @Volatile var broken: IOException? = null

        fun check() {
            if (cancelled) throw InterruptedIOException("download cancelled")
        }
    }

    /**
     * Download [url] to [dest]. If [dest] already exists and has the
     * matching size advertised by the server, the download is skipped.
     *
     * An interrupt gives up at once. Nothing interrupts a blocked socket
     * read (a minute on a stalled server), so the network part has a
     * thread of its own, which then ends without touching [dest].
     *
     * @param onProgress called with (bytesRead, totalBytes-or-null), on
     *   the calling thread.
     * @param onBroken called on the calling thread when the connection was
     *   lost and is about to be tried again.
     */
    fun download(
        url: String,
        dest: File,
        pauses: List<Long> = PAUSES,
        onBroken: (IOException) -> Unit = {},
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
    ) {
        val state = State()
        var failure: Throwable? = null
        val worker = thread(name = "tawc-download", isDaemon = true) {
            try {
                fetch(url, dest, state, pauses)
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
                state.broken?.let {
                    state.broken = null
                    onBroken(it)
                }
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

    /**
     * [fetchOnce] until it's through. A connection that breaks after bytes
     * arrived is tried again after each of [pauses], which start over with
     * every new byte. A download that never got one fails at once: there is
     * no network, or nothing at that address.
     */
    private fun fetch(url: String, dest: File, state: State, pauses: List<Long>) {
        var furthest = 0L
        var failures = 0
        while (true) {
            try {
                return fetchOnce(url, dest, state)
            } catch (e: IOException) {
                state.check()
                if (state.arrived > furthest) {
                    furthest = state.arrived
                    failures = 0
                }
                if (e is Final || furthest == 0L || failures == pauses.size) throw e
                Log.d(TAG, "Download broke at ${state.read} (${e.message}), trying again: $url")
                state.broken = e
                val until = System.nanoTime() + pauses[failures++] * 1_000_000
                while (System.nanoTime() < until) {
                    state.check()
                    Thread.sleep(50)
                }
            }
        }
    }

    private fun fetchOnce(url: String, dest: File, state: State) {
        val (resolvedUrl, contentLength) = try {
            head(url, state)
        } catch (e: IOException) {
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
        val part = File(dest.parentFile, dest.name + PART)
        val partId = File(dest.parentFile, dest.name + PART_ID)
        val id = if (partId.isFile) partId.readText() else ""
        // At least one byte is asked for, so a complete part gets its answer too.
        var from = if (id.isEmpty()) 0 else minOf(part.length(), (contentLength ?: Long.MAX_VALUE) - 1)

        val conn = (URL(resolvedUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            // The file as it is: offsets count in it, and Android would
            // otherwise unpack a body the server calls gzip.
            setRequestProperty("Accept-Encoding", "identity")
            if (from > 0) {
                setRequestProperty("Range", "bytes=$from-")
                // The whole file instead, if it's another one by now.
                setRequestProperty("If-Range", id)
            }
        }
        state.conn = conn

        try {
            state.check()
            val code = conn.responseCode
            if (from > 0 && code == HTTP_RANGE_NOT_SATISFIABLE) {
                partId.delete()
                return fetchOnce(url, dest, state)
            }
            if (code !in 200..299) throw httpError("GET", resolvedUrl, code)
            val range = if (code == HttpURLConnection.HTTP_PARTIAL) {
                CONTENT_RANGE.matchEntire(conn.getHeaderField("Content-Range").orEmpty())
            } else {
                null
            }
            if (range == null) {
                from = 0
            } else if (range.groupValues[1].toLong() != from) {
                partId.delete()
                throw IOException("Asked for bytes from $from, got ${range.value} for $url")
            }
            // For the truncation check below, the GET's own header is
            // authoritative for the stream we actually read — a redirect
            // can serve a different representation than the HEAD probe.
            val expectedBytes = if (range != null) {
                range.groupValues[2].toLongOrNull()
            } else {
                conn.contentLengthLong.takeIf { it > 0 }
            } ?: contentLength
            state.total = expectedBytes
            var read = from
            conn.inputStream.use { input ->
                state.check()
                onDisk {
                    if (from > 0) {
                        RandomAccessFile(part, "rw").use { it.setLength(from) }
                    } else {
                        partId.delete()
                        part.delete()
                        // What the rest can be asked for with. A weak tag can't.
                        val tag = conn.getHeaderField("ETag")?.takeIf { it.startsWith('"') }
                        (tag ?: conn.getHeaderField("Last-Modified"))?.let(partId::writeText)
                    }
                }
                state.read = read
                onDisk { FileOutputStream(part, true) }.use { out ->
                    val buf = ByteArray(CHUNK_BYTES)
                    while (true) {
                        val n = input.read(buf)
                        state.check()
                        if (n < 0) break
                        onDisk { out.write(buf, 0, n) }
                        read += n
                        state.read = read
                        state.arrived = maxOf(state.arrived, read)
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
                if (read > expectedBytes) partId.delete()
                throw IOException("Truncated download: got $read of $expectedBytes bytes for $url")
            }
        } finally {
            conn.disconnect()
        }

        state.check()
        partId.delete()
        if (!part.renameTo(dest)) {
            throw Final("Failed to rename ${part.path} -> ${dest.path}")
        }
    }

    /** A failure of the storage, such as a full one: trying again won't help. */
    private inline fun <T> onDisk(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw Final(e.message, e)
        }

    private fun httpError(method: String, url: String, code: Int): IOException {
        val message = "$method $url returned HTTP $code"
        return if (code in 400..499 && code != 408 && code != 429) Final(message) else IOException(message)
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
                    else -> throw httpError("HEAD", url, code)
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many redirects following $initialUrl")
    }
}
