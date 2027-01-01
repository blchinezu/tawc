package me.phie.tawc.folders

import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Answers tawcroot for the mounted folders (tawcroot/include/remote.h), on
 * a socket that is there only while something is mounted: without one,
 * programs get "not connected".
 */
internal object FolderServer {
    private const val TAG = "tawc"
    /** op, flags, and four numbers. */
    private const val HEAD = 40

    private val trees = ConcurrentHashMap<String, FolderTree>()
    private var socket = -1
    private val workers = Executors.newCachedThreadPool { Thread(it, "folder-serve").apply { isDaemon = true } }
    /** What is bound, however Android calls the way there. */
    private val SOURCE = Regex("/([^/]+)/${FolderStore.DIR}/([^/]+)/tree$")

    fun key(installId: String, folder: String) = "$installId/$folder"

    @Synchronized
    fun add(key: String, tree: FolderTree) {
        trees[key] = tree
        if (socket >= 0) return
        val s = FolderNative.listen("${FolderStore.DIR}-${android.os.Process.myUid()}".toByteArray())
        if (s < 0) throw ErrnoException("folders: listen", -s)
        socket = s
        thread(name = "folder-accept", isDaemon = true) {
            while (true) {
                val c = FolderNative.accept(s)
                if (c >= 0) workers.execute { serve(c) } else if (isOver(s)) break else if (c != -1 /* EPERM: another app */) Thread.sleep(20)
            }
            FolderNative.close(s)
        }
    }

    @Synchronized
    fun remove(key: String, tree: FolderTree) {
        trees.remove(key, tree)
        if (trees.isNotEmpty() || socket < 0) return
        val s = socket
        socket = -1
        FolderNative.shutdown(s)
    }

    @Synchronized
    private fun isOver(s: Int) = socket != s

    private fun serve(c: Int) {
        try {
            val m = FolderNative.recv(c)?.takeIf { it.size > HEAD } ?: return
            val b = ByteBuffer.wrap(m).order(ByteOrder.nativeOrder())
            val op = b.int
            val flags = b.int
            val args = LongArray(4) { b.long }
            val (source, path, path2) = (String(m, HEAD, m.size - HEAD, Charsets.ISO_8859_1).split('\u0000') + listOf("", ""))
            val tree = if (op == FolderOp.FDPATH) trees.values.firstOrNull { it.reads(path) }
            else SOURCE.find(source)?.let { trees[key(it.groupValues[1], it.groupValues[2])] }
            val a = tree?.handle(op, flags, args, path, path2) ?: FolderTree.Answer(-Errno.ENOTCONN)
            try {
                FolderNative.reply(c, a.rv.toLong(), a.data, a.pass?.fd ?: -1)
            } finally {
                a.pass?.close?.invoke()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "folders: request failed", t)
            FolderNative.reply(c, -Errno.EIO.toLong(), null, -1)
        } finally {
            FolderNative.close(c)
        }
    }
}

/** The local copies of one folder. [close] ends the watch. */
internal class NativeFolderDisk(private val base: String, private val closed: (watch: Int, name: String) -> Unit) : FolderDisk {
    private val watch = FolderNative.watchNew()
    @Volatile private var over = false

    init {
        thread(name = "folder-watch", isDaemon = true) {
            while (!over) {
                val events = ByteBuffer.wrap(FolderNative.watchRead(watch, -1) ?: break).order(ByteOrder.nativeOrder())
                while (!over && events.remaining() >= 8) {
                    val w = events.int
                    val name = ByteArray(events.int).also(events::get)
                    runCatching { closed(w, String(name, Charsets.ISO_8859_1)) }.onFailure { Log.w("tawc", "folders: watch", it) }
                }
            }
            FolderNative.close(watch)
        }
    }

    fun close() {
        over = true
        // Wakes the thread.
        FolderNative.watchEnd(watch, base.path)
    }

    private val String.path: ByteArray get() = toByteArray(Charsets.ISO_8859_1)

    override fun lstat(path: String): FolderDisk.Stat? =
        FolderNative.lstat(path.path)?.let(FolderDisk::stat)
    override fun place(staging: String, path: String, size: Long, mode: Int, atime: Long, mtime: Long): Int =
        FolderNative.place(staging.path, path.path, size, mode, atime, if (size > 0) FolderDisk.HOLLOW_NS else 0, mtime)
    override fun mkdir(path: String, mode: Int): Int = FolderNative.mkdir(path.path, mode)
    override fun symlink(target: String, path: String): Int = FolderNative.symlink(target.path, path.path)
    override fun unlink(path: String): Int = FolderNative.unlink(path.path)
    override fun rmdir(path: String): Int = FolderNative.rmdir(path.path)
    override fun rename(from: String, to: String): Int = FolderNative.rename(from.path, to.path)
    override fun chmod(path: String, mode: Int): Int = FolderNative.chmod(path.path, mode)
    override fun truncate(path: String, size: Long): Int = FolderNative.truncate(path.path, size)
    override fun utimens(path: String, atime: Long, atimeNs: Long, mtime: Long, mtimeNs: Long): Int =
        FolderNative.utimens(path.path, atime, atimeNs, mtime, mtimeNs)
    override fun remove(path: String, itself: Boolean) = FolderNative.remove(path.path, itself)
    override fun read(path: String): InputStream = Input(open(path, write = false))
    override fun write(path: String): OutputStream = Output(open(path, write = true))
    override fun sync(path: String): Int = FolderNative.sync(path.path)
    override fun writing(path: String): Boolean = FolderNative.writing(path.path)
    override fun watch(path: String): Int = FolderNative.watchAdd(watch, path.path)

    private fun open(path: String, write: Boolean): ParcelFileDescriptor {
        val fd = FolderNative.open(path.path, write)
        if (fd < 0) fail(-fd)
        return ParcelFileDescriptor.adoptFd(fd)
    }

    private class Input(private val fd: ParcelFileDescriptor) : FileInputStream(fd.fileDescriptor) {
        override fun close() {
            super.close()
            fd.close()
        }
    }

    private class Output(private val fd: ParcelFileDescriptor) : FileOutputStream(fd.fileDescriptor) {
        override fun close() {
            super.close()
            fd.close()
        }
    }
}

/** Files that Android reads through TAWC: as good as real ones for whatever gets the descriptor. */
internal class ProxyStreams(private val storage: StorageManager) : FolderStreams {
    override fun open(stream: FolderStream): FolderStreams.Passed {
        // One that waits for the other machine must not hold up the others.
        val t = HandlerThread("folder-read").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = stream.size
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                stream.read(offset, size, data)
            } catch (e: Failure) {
                throw ErrnoException("read", e.errno)
            } catch (e: Exception) {
                Log.w("tawc", "folders: read: $e")
                throw ErrnoException("read", Errno.EIO)
            }
            override fun onRelease() {
                stream.released()
                t.quitSafely()
            }
        }
        val p = try {
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(t.looper))
        } catch (e: java.io.IOException) {
            t.quitSafely()
            throw e
        }
        return FolderStreams.Passed(p.fd, Os.readlink("/proc/self/fd/${p.fd}")) { p.close() }
    }
}
