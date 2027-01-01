package me.phie.tawc.folders

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What the other machine answered instead of doing it. */
class SftpError(val code: Int, text: String) : IOException("$code $text") {
    companion object {
        const val EOF = 1
        const val NO_SUCH_FILE = 2
        const val PERMISSION_DENIED = 3
        const val FAILURE = 4
        const val UNSUPPORTED = 8
    }
}

/** The connection is gone, or doesn't answer any more. */
class SftpLost(text: String) : IOException(text)

/** What SFTP tells of a file. Times in seconds. [owner]: user and group in one, null if not known. */
data class Attr(val size: Long, val mode: Int, val mtime: Long, val atime: Long, val owner: Long? = null) {
    val isDir: Boolean get() = mode and FMT == DIR
    val isFile: Boolean get() = mode and FMT == FILE
    val isLink: Boolean get() = mode and FMT == LINK

    companion object {
        const val FMT = 0xF000
        const val DIR = 0x4000
        const val FILE = 0x8000
        const val LINK = 0xA000
    }
}

/**
 * SFTP version 3 over the streams of an `ssh -s sftp` (notes/remote-folders.md).
 * Any number of requests at once, from any thread: what ends with `Later`
 * only sends. Names are bytes, kept as Latin-1 text all the way.
 *
 * The connection counts as lost once a request got no answer for [timeoutMs]
 * and nothing else came in meanwhile either.
 */
class Sftp(
    input: InputStream,
    private val output: OutputStream,
    private val timeoutMs: Long,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    /** It is over, once. */
    private val onEnd: () -> Unit = {},
) {
    private class Packet(type: Int) {
        private val out = ByteArrayOutputStream(64)
        val bytes: ByteArrayOutputStream get() = out

        init {
            out.write(type)
        }

        fun u32(v: Int) = apply { for (shift in 24 downTo 0 step 8) out.write(v ushr shift) }
        fun u64(v: Long) = u32((v ushr 32).toInt()).u32(v.toInt())
        fun str(v: ByteArray, n: Int = v.size) = apply {
            u32(n)
            out.write(v, 0, n)
        }
        fun str(v: String) = str(v.toByteArray(Charsets.ISO_8859_1))
        fun attrs(mode: Int? = null, atime: Long? = null, mtime: Long? = null) = apply {
            u32((if (mode != null) HAS_MODE else 0) or (if (mtime != null) HAS_TIMES else 0))
            mode?.let { u32(it) }
            if (mtime != null) u32((atime ?: mtime).toInt()).u32(mtime.toInt())
        }
    }

    /** An answer, read from after its id. */
    class Reply(val type: Int, private val b: ByteArray, private val start: Int) {
        private var at = start

        private fun u8(): Int = if (at < b.size) b[at++].toInt() and 255 else throw SftpLost("short answer")
        fun u32(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
        fun u64(): Long = (u32().toLong() shl 32) or (u32().toLong() and 0xffffffffL)
        fun bytes(): ByteArray {
            val n = u32()
            if (n < 0 || n > b.size - at) throw SftpLost("short answer")
            return b.copyOfRange(at, at + n).also { at += n }
        }
        fun name() = String(bytes(), Charsets.ISO_8859_1)
        val atEnd: Boolean get() = at >= b.size
        fun rewind() = apply { at = start }
        fun attr(): Attr {
            val has = u32()
            val size = if (has and HAS_SIZE != 0) u64() else 0
            val owner = if (has and HAS_OWNER != 0) u64() else null
            val mode = if (has and HAS_MODE != 0) u32() else 0
            val atime = if (has and HAS_TIMES != 0) u32().toLong() and 0xffffffffL else 0
            val mtime = if (has and HAS_TIMES != 0) u32().toLong() and 0xffffffffL else 0
            if (has and HAS_MORE != 0) repeat(u32()) {
                bytes()
                bytes()
            }
            return Attr(size, mode, mtime, atime, owner)
        }
    }

    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<Reply>>()
    private val queue = LinkedBlockingQueue<ByteArrayOutputStream>()
    private val input = DataInputStream(input.buffered(256 * 1024))
    private val extensions = HashSet<String>()
    @Volatile private var lastIn = 0L

    /** Why it is over, null while it works. */
    @Volatile var dead: String? = null
        private set

    /** How much one read or write asks for at most; less for servers that give less. */
    @Volatile var chunk = 0
        private set

    val inFlight: Int get() = waiting.size

    private val told = CountDownLatch(1)
    /** It is over: waits until all that waited for an answer know. */
    fun awaitEnd() {
        told.await(5, TimeUnit.SECONDS)
    }

    init {
        write(Packet(INIT).u32(3).bytes)
        output.flush()
        val version = packet()
        if (version.type != VERSION) throw SftpLost("no SFTP there")
        // Its "id" was the version.
        while (!version.atEnd) {
            extensions += version.name()
            version.bytes()
        }
        // OpenSSH takes this much, others only have to take 32 KB.
        chunk = if ("statvfs@openssh.com" in extensions) 128 * 1024 else 32 * 1024
        lastIn = now()
        thread(name = "sftp-in", isDaemon = true) {
            try {
                while (true) {
                    val (id, reply) = answer()
                    lastIn = now()
                    waiting.remove(id)?.complete(reply)
                }
            } catch (t: Throwable) {
                fail(t.message ?: "closed")
            }
        }
        // Of its own: with a dead line a write blocks for good, and nobody else may.
        thread(name = "sftp-out", isDaemon = true) {
            try {
                while (dead == null) {
                    var b: ByteArrayOutputStream? = queue.take()
                    synchronized(batch) {}
                    while (b != null && dead == null) {
                        write(b)
                        b = queue.poll()
                    }
                    output.flush()
                }
            } catch (t: Throwable) {
                fail(t.message ?: "closed")
            }
        }
    }

    private fun raw(): ByteArray {
        val n = input.readInt()
        if (n !in 1..MAX_PACKET) throw SftpLost("no SFTP there")
        return ByteArray(n).also(input::readFully)
    }

    private fun packet(): Reply = raw().let { Reply(it[0].toInt() and 255, it, 5) }

    private fun answer(): Pair<Int, Reply> {
        val b = raw()
        val id = Reply(0, b, 1).u32()
        return id to Reply(b[0].toInt() and 255, b, 5)
    }

    private fun write(b: ByteArrayOutputStream) {
        val n = b.size()
        output.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        b.writeTo(output)
    }

    /** Ends it; whatever waits for an answer gets [SftpLost]. */
    fun fail(why: String) {
        synchronized(this) {
            if (dead != null) return
            dead = why
        }
        for (id in waiting.keys) waiting.remove(id)?.completeExceptionally(SftpLost(why))
        told.countDown()
        queue.clear()
        queue.offer(ByteArrayOutputStream())
        runCatching { output.close() }
        runCatching { input.close() }
        onEnd()
    }

    private val batch = Any()

    /** What [ask] asks for leaves in one go: some networks hold a second small packet back until the first has arrived. Only for the `...Later` ones. */
    fun <T> together(ask: () -> T): T = synchronized(batch, ask)

    private fun send(type: Int, fill: Packet.() -> Unit): CompletableFuture<Reply> {
        dead?.let { throw SftpLost(it) }
        val id = ids.getAndIncrement()
        val f = CompletableFuture<Reply>()
        waiting[id] = f
        queue.offer(Packet(type).u32(id).apply(fill).bytes)
        dead?.let { waiting.remove(id)?.completeExceptionally(SftpLost(it)) }
        return f
    }

    private fun extended(name: String, fill: Packet.() -> Unit) = send(EXTENDED) {
        str(name)
        fill()
    }

    /** Waits for an answer. */
    fun take(f: CompletableFuture<Reply>): Reply {
        val asked = now()
        while (true) {
            val left = maxOf(asked, lastIn) + timeoutMs - now()
            if (left <= 0) {
                fail("no answer")
                throw SftpLost("no answer")
            }
            try {
                return f.get(left, TimeUnit.MILLISECONDS)
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (_: TimeoutException) {
                // Something else may have come in since.
            }
        }
    }

    /** For an answer that says only whether it worked. */
    fun check(f: CompletableFuture<Reply>) = check(take(f))

    private fun check(r: Reply) {
        if (r.type != STATUS) throw SftpLost("unexpected answer ${r.type}")
        val code = r.u32()
        if (code != 0) throw SftpError(code, if (r.atEnd) "" else r.name())
    }

    private fun take(f: CompletableFuture<Reply>, type: Int): Reply {
        val r = take(f)
        if (r.type == STATUS) check(r)
        if (r.type != type) throw SftpLost("unexpected answer ${r.type}")
        return r
    }

    fun lstatLater(path: String) = send(LSTAT) { str(path) }
    fun attrOf(f: CompletableFuture<Reply>): Attr = take(f, ATTRS).attr()
    fun lstat(path: String): Attr = attrOf(lstatLater(path))
    /** Null: there is nothing of that name. */
    fun lookOf(f: CompletableFuture<Reply>): Attr? = try {
        attrOf(f)
    } catch (e: SftpError) {
        if (e.code != SftpError.NO_SUCH_FILE) throw e
        null
    }
    fun stat(path: String): Attr = attrOf(send(STAT) { str(path) })
    fun fstatLater(handle: ByteArray) = send(FSTAT) { str(handle) }

    fun realpathLater(path: String) = send(REALPATH) { str(path) }
    fun realpath(path: String): String = nameOf(realpathLater(path))
    fun readlinkLater(path: String) = send(READLINK) { str(path) }
    fun nameOf(f: CompletableFuture<Reply>): String = take(f, NAME).run {
        u32()
        name()
    }

    fun openLater(path: String, flags: Int, mode: Int? = null) = send(OPEN) { str(path).u32(flags).attrs(mode) }
    fun handleOf(f: CompletableFuture<Reply>): ByteArray = take(f, HANDLE).bytes()
    fun open(path: String, flags: Int, mode: Int? = null): ByteArray = handleOf(openLater(path, flags, mode))
    fun closeLater(handle: ByteArray) = send(CLOSE) { str(handle) }
    /** Nobody wants to know how that went. */
    fun closeQuietly(handle: ByteArray) {
        runCatching { closeLater(handle) }
    }

    fun readLater(handle: ByteArray, offset: Long, n: Int) = send(READ) { str(handle).u64(offset).u32(n) }
    /** Null at the end of the file. */
    fun dataOf(f: CompletableFuture<Reply>): ByteArray? {
        val r = take(f)
        // Read-ahead is looked at more than once.
        synchronized(r) {
            r.rewind()
            if (r.type == DATA) return r.bytes()
            try {
                check(r)
            } catch (e: SftpError) {
                if (e.code == SftpError.EOF) return null
                throw e
            }
            throw SftpLost("unexpected answer ${r.type}")
        }
    }
    /** The server gave only [n] of what was asked for, not at the end of the file: ask for that much from now on. */
    fun gaveOnly(n: Int) {
        if (n in MIN_CHUNK until chunk) chunk = n
    }
    fun writeLater(handle: ByteArray, offset: Long, b: ByteArray, n: Int) = send(WRITE) { str(handle).u64(offset).str(b, n) }

    fun setstatLater(path: String, mode: Int? = null, atime: Long? = null, mtime: Long? = null) =
        send(SETSTAT) { str(path).attrs(mode, atime, mtime) }
    fun fsetstatLater(handle: ByteArray, mode: Int?, atime: Long?, mtime: Long?) =
        send(FSETSTAT) { str(handle).attrs(mode, atime, mtime) }

    fun removeLater(path: String) = send(REMOVE) { str(path) }
    fun rmdirLater(path: String) = send(RMDIR) { str(path) }
    fun mkdirLater(path: String, mode: Int) = send(MKDIR) { str(path).attrs(mode) }
    /** OpenSSH has the two the other way around than the standard, and everybody follows it. */
    fun symlinkLater(target: String, path: String) = send(SYMLINK) { str(target).str(path) }
    /** Whether [renameLater] takes the place of what is there. */
    val replaces: Boolean get() = POSIX_RENAME in extensions
    fun renameLater(from: String, to: String) =
        if (replaces) extended(POSIX_RENAME) { str(from).str(to) } else send(RENAME) { str(from).str(to) }

    /** [from] takes the place of [to], a file that is called [aside] meanwhile if the server doesn't replace any. */
    fun replace(from: String, to: String, aside: String?) {
        try {
            return check(renameLater(from, to))
        } catch (e: SftpError) {
            if (replaces || aside == null || e.code == SftpError.NO_SUCH_FILE || e.code == SftpError.PERMISSION_DENIED) throw e
        }
        check(renameLater(to, aside))
        try {
            check(renameLater(from, to))
        } catch (e: SftpError) {
            check(renameLater(aside, to))
            throw e
        }
        runCatching { check(removeLater(aside)) }
    }

    /** Names and what is known of them, without `.` and `..`. */
    fun list(path: String): List<Pair<String, Attr>> {
        val handle = handleOf(send(OPENDIR) { str(path) })
        val out = ArrayList<Pair<String, Attr>>()
        try {
            // Several requests ahead: a long folder in few round trips.
            val asked = ArrayDeque<CompletableFuture<Reply>>()
            var end = false
            while (!end || asked.isNotEmpty()) {
                // Not after every answer: most folders end within the first ones, and each that was sent is waited for.
                if (!end && asked.size <= READDIR_AHEAD / 2) together { while (asked.size < READDIR_AHEAD) asked += send(READDIR) { str(handle) } }
                val r = take(asked.removeFirst())
                if (r.type == NAME) {
                    repeat(r.u32()) {
                        val name = r.name()
                        r.bytes()
                        val attr = r.attr()
                        // A name with a slash would be a path to somewhere else.
                        if (name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name) out += name to attr
                    }
                } else {
                    try {
                        check(r)
                    } catch (e: SftpError) {
                        if (e.code != SftpError.EOF) throw e
                    }
                    end = true
                }
            }
        } finally {
            closeQuietly(handle)
        }
        return out
    }

    /** statvfs: bsize, frsize, blocks, bfree, bavail, files, ffree, favail, fsid, flag, namemax. */
    fun statvfs(path: String): LongArray {
        if ("statvfs@openssh.com" !in extensions) throw SftpError(SftpError.UNSUPPORTED, "")
        val r = take(extended("statvfs@openssh.com") { str(path) }, EXTENDED_REPLY)
        return LongArray(11) { r.u64() }
    }

    companion object {
        // Flags of open.
        const val O_READ = 1
        const val O_WRITE = 2
        const val O_CREATE = 8
        const val O_TRUNCATE = 16
        const val O_EXCLUSIVE = 32

        private const val HAS_SIZE = 1
        private const val HAS_OWNER = 2
        private const val HAS_MODE = 4
        private const val HAS_TIMES = 8
        private const val HAS_MORE = 1 shl 31

        private const val INIT = 1
        private const val VERSION = 2
        private const val OPEN = 3
        private const val CLOSE = 4
        private const val READ = 5
        private const val WRITE = 6
        private const val LSTAT = 7
        private const val FSTAT = 8
        private const val SETSTAT = 9
        private const val FSETSTAT = 10
        private const val OPENDIR = 11
        private const val READDIR = 12
        private const val REMOVE = 13
        private const val MKDIR = 14
        private const val RMDIR = 15
        private const val REALPATH = 16
        private const val STAT = 17
        private const val RENAME = 18
        private const val READLINK = 19
        private const val SYMLINK = 20
        private const val STATUS = 101
        private const val HANDLE = 102
        private const val DATA = 103
        private const val NAME = 104
        private const val ATTRS = 105
        private const val EXTENDED = 200
        private const val EXTENDED_REPLY = 201

        private const val POSIX_RENAME = "posix-rename@openssh.com"
        private const val MAX_PACKET = 1 shl 20
        private const val MIN_CHUNK = 4096
        private const val READDIR_AHEAD = 8
    }
}
