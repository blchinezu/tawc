package me.phie.tawc.folders

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** An sftp-server as OpenSSH's is: one request after the other, in order. Paths are the real ones. */
internal class FakeSftpServer(private val home: Path) {
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val connections = AtomicInteger()
    val requests = AtomicInteger()
    /** Bytes of contents it gave and took. */
    val given = AtomicLong()
    val taken = AtomicLong()
    /** How long the way there and back takes. Requests don't wait for each other. */
    @Volatile var delayMs = 0L
    /** Nothing is answered any more, nor read. */
    @Volatile var silent = false
    /** It does what it is told, but no answer gets through any more. */
    @Volatile var mute = false
    /** New connections fail, and how many did. */
    val failed = AtomicInteger()
    @Volatile var down = false
    /** No more than this much per read, as some servers do. */
    @Volatile var maxRead = Int.MAX_VALUE
    /** Answers this instead of doing what it says: (request type, path) -> code. */
    @Volatile var refuse: (Int, String) -> Int? = { _, _ -> null }
    /** As OpenSSH's own, or as others have it: a rename doesn't replace anything. */
    @Volatile var replaces = true
    /** Runs before a request is done. */
    @Volatile var before: (Int, String) -> Unit = { _, _ -> }

    fun connect(timeoutMs: Long = 2_000): Sftp {
        if (down) { failed.incrementAndGet(); throw IOException("no route") }
        val client = Socket(listener.inetAddress, listener.localPort)
        val server = listener.accept()
        // As ssh has it, otherwise small packets wait for each other.
        client.tcpNoDelay = true
        server.tcpNoDelay = true
        connections.incrementAndGet()
        sockets += server
        thread(isDaemon = true) { runCatching { Session(server).run() }; server.close() }
        return Sftp(client.getInputStream(), client.getOutputStream(), timeoutMs)
    }

    /** The line is cut. */
    fun cut() {
        for (s in sockets) s.close()
        sockets.clear()
    }

    fun close() {
        cut()
        listener.close()
    }

    private class Open(val file: FileChannel?, val names: Iterator<Path>?, val path: Path)

    private inner class Session(private val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val handles = HashMap<String, Open>()
        private var next = 0
        private lateinit var b: ByteBuffer
        private var answer = java.io.ByteArrayOutputStream()

        private fun u32(v: Int) = answer.write(ByteBuffer.allocate(4).putInt(v).array())
        private fun u64(v: Long) = answer.write(ByteBuffer.allocate(8).putLong(v).array())
        private fun bytes(v: ByteArray) { u32(v.size); answer.write(v) }
        private fun str(v: String) = bytes(v.toByteArray(Charsets.ISO_8859_1))
        private fun inBytes() = ByteArray(b.int).also { b.get(it) }
        private fun inStr() = String(inBytes(), Charsets.ISO_8859_1)

        private fun packet(): Int {
            val a = ByteArray(input.readInt())
            input.readFully(a)
            b = ByteBuffer.wrap(a)
            return b.get().toInt() and 255
        }

        private fun send() {
            val a = answer.toByteArray()
            if (mute) return
            val all = ByteBuffer.allocate(4).putInt(a.size).array() + a
            way.schedule({ runCatching { out.write(all); out.flush() } }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        private val way = java.util.concurrent.ScheduledThreadPoolExecutor(1) { Thread(it, "way").apply { isDaemon = true } }

        fun run() {
            check(packet() == 1)
            answer.write(2); u32(3)
            for (e in listOfNotNull("posix-rename@openssh.com".takeIf { replaces }, "statvfs@openssh.com")) { str(e); str("1") }
            send()
            while (true) {
                val type = packet()
                while (silent) Thread.sleep(20)
                if (socket.isClosed) return
                requests.incrementAndGet()
                val id = b.int
                answer = java.io.ByteArrayOutputStream()
                val code = try { serve(type, id) } catch (_: NoSuchFileException) { 2 } catch (_: java.nio.file.AccessDeniedException) { 3 } catch (_: IOException) { 4 }
                if (code != null) {
                    answer = java.io.ByteArrayOutputStream()
                    answer.write(101); u32(id); u32(code); str("code $code"); str("")
                }
                send()
            }
        }

        private fun head(type: Int, id: Int) { answer.write(type); u32(id) }
        private fun path(type: Int): Path {
            val p = inStr()
            before(type, p)
            refuse(type, p)?.let { throw Refused(it) }
            return if (p.startsWith("/")) Path.of(p) else home.resolve(p).normalize()
        }

        private fun attrs(p: Path, follow: Boolean) {
            val o = if (follow) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
            val a = Files.readAttributes(p, "unix:mode,size,lastModifiedTime,lastAccessTime", *o)
            u32(1 or 4 or 8)
            u64(a["size"] as Long); u32(a["mode"] as Int)
            u32((a["lastAccessTime"] as java.nio.file.attribute.FileTime).toMillis().div(1000).toInt())
            u32((a["lastModifiedTime"] as java.nio.file.attribute.FileTime).toMillis().div(1000).toInt())
        }

        private fun setAttrs(p: Path) {
            val has = b.int
            if (has and 1 != 0) b.long
            if (has and 4 != 0) Files.setAttribute(p, "unix:mode", b.int and 0xFFF or 0)
            if (has and 8 != 0) {
                b.int
                Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.fromMillis(b.int * 1000L))
            }
        }

        /** Null: [answer] has it. */
        private fun serve(type: Int, id: Int): Int? = try { done(type, id) } catch (e: Refused) { e.code }

        private fun done(type: Int, id: Int): Int? {
            when (type) {
                3 -> {
                    val p = path(type)
                    val f = b.int
                    val options = HashSet<java.nio.file.OpenOption>()
                    if (f and 1 != 0) options += StandardOpenOption.READ
                    if (f and 2 != 0) options += StandardOpenOption.WRITE
                    if (f and 32 != 0 && Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return 4
                    if (f and 8 != 0) options += StandardOpenOption.CREATE
                    if (f and 16 != 0) options += StandardOpenOption.TRUNCATE_EXISTING
                    if (Files.isDirectory(p)) return 4
                    val fresh = !Files.exists(p)
                    val c = FileChannel.open(p, options)
                    if (fresh && b.int and 4 != 0) Files.setAttribute(p, "unix:mode", b.int and 0xFFF)
                    head(102, id); str(handle(Open(c, null, p)))
                    return null
                }
                4 -> { handles.remove(inStr())?.file?.close(); return 0 }
                5 -> {
                    val h = handles[inStr()]!!; val at = b.long; val n = minOf(b.int, maxRead)
                    before(5, h.path.toString())
                    val d = ByteBuffer.allocate(n)
                    val got = h.file!!.read(d, at)
                    if (got <= 0) return 1
                    given.addAndGet(got.toLong())
                    head(103, id); bytes(d.array().copyOf(got))
                    return null
                }
                6 -> {
                    val h = handles[inStr()]!!; val at = b.long; val d = inBytes()
                    before(6, h.path.toString())
                    refuse(6, h.path.toString())?.let { return it }
                    taken.addAndGet(d.size.toLong())
                    h.file!!.write(ByteBuffer.wrap(d), at)
                    return 0
                }
                7, 17 -> { val p = path(type); head(105, id); attrs(p, follow = type == 17); return null }
                8 -> { val h = handles[inStr()]!!; head(105, id); attrs(h.path, follow = true); return null }
                18 -> {
                    val from = path(type); val to = path(type)
                    if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) return 4
                    Files.move(from, to)
                    return 0
                }
                9 -> { setAttrs(path(type)); return 0 }
                10 -> { setAttrs(handles[inStr()]!!.path); return 0 }
                11 -> {
                    val p = path(type)
                    val names = Files.newDirectoryStream(p).use { it.toList() }
                    head(102, id); str(handle(Open(null, names.iterator(), p)))
                    return null
                }
                12 -> {
                    val h = handles[inStr()]!!
                    val some = ArrayList<Path>()
                    while (h.names!!.hasNext() && some.size < 100) some.add(h.names.next())
                    if (some.isEmpty()) return 1
                    head(104, id); u32(some.size)
                    for (p in some) { str(p.fileName.toString()); str("long"); attrs(p, follow = false) }
                    return null
                }
                13 -> { val p = path(type); if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return 4; Files.delete(p); return 0 }
                14 -> {
                    val p = path(type)
                    try { Files.createDirectory(p) } catch (_: FileAlreadyExistsException) { return 4 }
                    if (b.int and 4 != 0) Files.setAttribute(p, "unix:mode", b.int and 0xFFF)
                    return 0
                }
                15 -> { val p = path(type); if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return 4; try { Files.delete(p) } catch (_: DirectoryNotEmptyException) { return 4 }; return 0 }
                16 -> { val p = path(type); head(104, id); u32(1); str(p.toRealPath().toString()); str(""); u32(0); return null }
                19 -> { val p = path(type); head(104, id); u32(1); str(Files.readSymbolicLink(p).toString()); str(""); u32(0); return null }
                20 -> { val target = inStr(); val p = path(type); Files.createSymbolicLink(p, Path.of(target)); return 0 }
                200 -> when (inStr()) {
                    "posix-rename@openssh.com" -> {
                        val from = path(type); val to = path(type)
                        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                        return 0
                    }
                    "statvfs@openssh.com" -> { path(type); head(201, id); for (v in listOf(4096L, 4096, 1000, 500, 400, 100, 50, 50, 0, 0, 255)) u64(v); return null }
                }
            }
            return 8
        }

        private fun handle(o: Open) = "h${next++}".also { handles[it] = o }
    }

    private class Refused(val code: Int) : RuntimeException()
}
