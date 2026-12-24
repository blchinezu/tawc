package me.phie.tawc.tasks

import android.system.Os
import java.io.File
import java.io.InputStream

/** What a process scan reads from `/proc`; tests replay recorded processes. */
internal interface ProcFs {
    fun pids(): List<Int>

    /** The target of `/proc/<pid>/<name>` (`cwd`, `exe`, `root`), or null. */
    fun link(pid: Int, name: String): String?

    /** The start (4 KiB) of a small file such as `comm`, or null. */
    fun small(pid: Int, name: String): String?

    fun maps(pid: Int): InputStream?
}

internal object RealProcFs : ProcFs {
    override fun pids(): List<Int> = File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }

    override fun link(pid: Int, name: String): String? = try {
        Os.readlink("/proc/$pid/$name")
    } catch (_: Throwable) {
        null
    }

    override fun small(pid: Int, name: String): String? = try {
        File("/proc/$pid/$name").inputStream().use { s ->
            val buf = ByteArray(4096)
            val n = s.read(buf)
            if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
        }
    } catch (_: Throwable) {
        null
    }

    override fun maps(pid: Int): InputStream? = try {
        File("/proc/$pid/maps").inputStream()
    } catch (_: Throwable) {
        null
    }
}

/**
 * Calls [onPath] with the file of every executable mapping in [maps] (the
 * text of `/proc/<pid>/maps`) until it returns true. A browser process has
 * thousands of lines, so all but the few executable ones are dropped by
 * the one byte that says so: `start-end r-xp offset dev inode path`.
 */
internal fun executableMappings(maps: InputStream, onPath: (String) -> Boolean) {
    var buf = ByteArray(16 * 1024)
    var start = 0
    var end = 0
    while (true) {
        var newline = start
        while (newline < end && buf[newline] != NEWLINE) newline++
        if (newline < end) {
            val path = executablePath(buf, start, newline)
            if (path != null && onPath(path)) return
            start = newline + 1
            continue
        }
        // The rest of this line is still to come.
        if (start > 0) {
            buf.copyInto(buf, 0, start, end)
            end -= start
            start = 0
        }
        if (end == buf.size) buf = buf.copyOf(buf.size * 2)
        val n = maps.read(buf, end, buf.size - end)
        if (n <= 0) {
            executablePath(buf, 0, end)?.let(onPath)
            return
        }
        end += n
    }
}

/** The file in the maps line `buf[start, end)` if it is mapped executable. */
private fun executablePath(buf: ByteArray, start: Int, end: Int): String? {
    var i = start
    while (i < end && buf[i] != SPACE) i++
    // " r-xp"
    if (i + 3 >= end || buf[i + 3] != EXECUTABLE) return null
    i += 4
    while (i < end && buf[i] != SLASH) {
        // [vdso], [anon:...]: no file.
        if (buf[i] == BRACKET) return null
        i++
    }
    return if (i < end) String(buf, i, end - i, Charsets.UTF_8) else null
}

private const val NEWLINE = '\n'.code.toByte()
private const val SPACE = ' '.code.toByte()
private const val SLASH = '/'.code.toByte()
private const val BRACKET = '['.code.toByte()
private const val EXECUTABLE = 'x'.code.toByte()
