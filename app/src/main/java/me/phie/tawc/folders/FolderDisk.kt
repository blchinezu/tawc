package me.phie.tawc.folders

import java.io.InputStream
import java.io.OutputStream

/** Linux' error numbers, the same on every architecture TAWC runs on. */
internal object Errno {
    const val ENOENT = 2
    const val EIO = 5
    const val EACCES = 13
    const val EBUSY = 16
    const val EEXIST = 17
    const val ENOTDIR = 20
    const val EISDIR = 21
    const val EINVAL = 22
    const val ENOSPC = 28
    const val EROFS = 30
    const val ENAMETOOLONG = 36
    const val ENOSYS = 38
    const val ENOTEMPTY = 39
    const val EOPNOTSUPP = 95
    const val ENOTCONN = 107
    const val ETIMEDOUT = 110
    const val ESTALE = 116
    const val ECANCELED = 125
}

/** An error number for the program that asked. */
internal class Failure(val errno: Int) : Exception("errno $errno")

internal fun fail(errno: Int): Nothing = throw Failure(errno)

/**
 * The calls for the local copies. Paths are bytes as Latin-1 text. What
 * answers a number says 0 or -errno.
 */
internal interface FolderDisk {
    /** [sec] and [nsec]: the last change. [hollow]: only the size is right, the contents aren't here. */
    class Stat(val mode: Int, val size: Long, val sec: Long, val nsec: Long, val hollow: Boolean)

    fun lstat(path: String): Stat?
    /** A file that says it has [size] bytes and is marked as hollow, made as [staging] and put in place in one step. */
    fun place(staging: String, path: String, size: Long, mode: Int, atime: Long, mtime: Long): Int
    fun mkdir(path: String, mode: Int): Int
    fun symlink(target: String, path: String): Int
    fun unlink(path: String): Int
    fun rmdir(path: String): Int
    fun rename(from: String, to: String): Int
    fun chmod(path: String, mode: Int): Int
    fun truncate(path: String, size: Long): Int
    /** Not through a link. */
    fun utimens(path: String, atime: Long, atimeNs: Long, mtime: Long, mtimeNs: Long): Int
    /** What is in the folder [path], and with [itself] the folder (or file) too. */
    fun remove(path: String, itself: Boolean)
    /** Throws [Failure]. */
    fun read(path: String): InputStream
    /** Over what is in it, from the start. Throws [Failure]. */
    fun write(path: String): OutputStream
    /** Onto the disk, for good. */
    fun sync(path: String): Int
    /** Whether any program has it open for writing. */
    fun writing(path: String): Boolean
    /** From now on [FolderTree.closed] hears of files in the folder [path] with the number this returns; below 0: it won't. */
    fun watch(path: String): Int

    companion object {
        /**
         * Nanoseconds of the last access that mark a hollow file, for
         * tawcroot too (`TAWC_REMOTE_HOLLOW_NS` in include/remote.h).
         */
        const val HOLLOW_NS = 246_813_579L
        /** Instead of nanoseconds: now, and as it is. */
        const val NOW_NS = 0x3fffffffL
        const val OMIT_NS = 0x3ffffffeL

        /** From [FolderNative.lstat]. */
        fun stat(a: LongArray) = Stat(a[0].toInt(), a[1], a[2], a[3], hollow = a[4] == HOLLOW_NS)
    }
}

/** A file that is read from the other machine as a program reads it. */
internal interface FolderStream {
    val size: Long
    /** How many bytes of [into] it filled, 0 at the end. Throws [Failure]. */
    fun read(offset: Long, n: Int, into: ByteArray): Int
    /** No program has it open any more. */
    fun released()
}

internal interface FolderStreams {
    /** [link]: what `/proc/self/fd/` says about it, which tells it apart from others. */
    class Passed(val fd: Int, val link: String, val close: () -> Unit)

    fun open(stream: FolderStream): Passed
}
