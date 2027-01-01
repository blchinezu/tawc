package me.phie.tawc.folders

import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** [FolderDisk] on this PC. What programs have open for writing is told by the test ([openForWriting]). */
internal class JvmDisk : FolderDisk {
    val openForWriting: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val watches = ConcurrentHashMap<String, Int>()
    private val numbers = AtomicInteger()

    private fun stat(p: Path) = Files.readAttributes(p, "unix:mode,size,lastModifiedTime,lastAccessTime", LinkOption.NOFOLLOW_LINKS)
    private inline fun call(f: () -> Unit): Int = try { f(); 0 } catch (_: NoSuchFileException) { -Errno.ENOENT } catch (_: java.io.IOException) { -Errno.EIO }

    override fun lstat(path: String): FolderDisk.Stat? = try {
        val a = stat(Path.of(path))
        val t = (a["lastModifiedTime"] as FileTime).toInstant()
        FolderDisk.Stat(a["mode"] as Int, a["size"] as Long, t.epochSecond, t.nano.toLong(), (a["lastAccessTime"] as FileTime).toInstant().nano.toLong() == FolderDisk.HOLLOW_NS)
    } catch (_: java.io.IOException) { null }

    /** No new file fits on it. */
    @Volatile var full = false
    override fun place(staging: String, path: String, size: Long, mode: Int, atime: Long, mtime: Long): Int = call {
        if (full) throw java.io.IOException("full")
        RandomAccessFile(staging, "rw").use { it.setLength(size) }
        val s = Path.of(staging)
        Files.setAttribute(s, "unix:mode", mode)
        val seen = FileTime.from(java.time.Instant.ofEpochSecond(atime, if (size > 0) FolderDisk.HOLLOW_NS else 0))
        Files.getFileAttributeView(s, BasicFileAttributeView::class.java).setTimes(FileTime.from(mtime, TimeUnit.SECONDS), seen, null)
        Files.move(s, Path.of(path), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
    override fun mkdir(path: String, mode: Int): Int = call { Files.createDirectory(Path.of(path)); Files.setAttribute(Path.of(path), "unix:mode", mode) }
    override fun symlink(target: String, path: String): Int = call { Files.createSymbolicLink(Path.of(path), Path.of(target)) }
    override fun unlink(path: String): Int = call { Files.delete(Path.of(path)) }
    override fun rmdir(path: String): Int = call { Files.delete(Path.of(path)) }
    override fun rename(from: String, to: String): Int = call { Files.move(Path.of(from), Path.of(to), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
    override fun chmod(path: String, mode: Int): Int = call { Files.setAttribute(Path.of(path), "unix:mode", mode) }
    override fun truncate(path: String, size: Long): Int = call { RandomAccessFile(path, "rw").use { it.setLength(size) } }
    override fun utimens(path: String, atime: Long, atimeNs: Long, mtime: Long, mtimeNs: Long): Int = call {
        fun time(sec: Long, ns: Long) = when (ns) {
            FolderDisk.NOW_NS -> FileTime.from(java.time.Instant.now())
            FolderDisk.OMIT_NS -> null
            else -> FileTime.from(java.time.Instant.ofEpochSecond(sec, ns))
        }
        Files.getFileAttributeView(Path.of(path), BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS).setTimes(time(mtime, mtimeNs), time(atime, atimeNs), null)
    }
    override fun remove(path: String, itself: Boolean) {
        val p = Path.of(path)
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.newDirectoryStream(p).use { d -> d.forEach { remove(it.toString(), true) } }
        if (itself) Files.deleteIfExists(p)
    }
    override fun read(path: String): InputStream = Files.newInputStream(Path.of(path))
    override fun write(path: String): OutputStream = Files.newOutputStream(Path.of(path), java.nio.file.StandardOpenOption.WRITE)
    override fun sync(path: String): Int = 0
    override fun writing(path: String): Boolean = path in openForWriting
    /** No folder can be watched any more. */
    @Volatile var blind = false
    override fun watch(path: String): Int = if (blind) -28 else watches.getOrPut(path) { numbers.incrementAndGet() }
}
