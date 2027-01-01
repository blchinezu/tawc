package me.phie.tawc.folders

/** compositor/src/folders_jni.rs. Paths are bytes; what fails is -errno. */
internal object FolderNative {
    init {
        System.loadLibrary("compositor")
    }

    @JvmStatic external fun listen(name: ByteArray): Int
    @JvmStatic external fun accept(socket: Int): Int
    @JvmStatic external fun recv(fd: Int): ByteArray?
    @JvmStatic external fun reply(fd: Int, rv: Long, data: ByteArray?, pass: Int): Int
    @JvmStatic external fun close(fd: Int)
    @JvmStatic external fun shutdown(fd: Int)

    @JvmStatic external fun lstat(path: ByteArray): LongArray?
    @JvmStatic external fun place(staging: ByteArray, path: ByteArray, size: Long, mode: Int, atime: Long, atimeNs: Long, mtime: Long): Int
    @JvmStatic external fun mkdir(path: ByteArray, mode: Int): Int
    @JvmStatic external fun symlink(target: ByteArray, path: ByteArray): Int
    @JvmStatic external fun unlink(path: ByteArray): Int
    @JvmStatic external fun rmdir(path: ByteArray): Int
    @JvmStatic external fun rename(from: ByteArray, to: ByteArray): Int
    @JvmStatic external fun chmod(path: ByteArray, mode: Int): Int
    @JvmStatic external fun truncate(path: ByteArray, size: Long): Int
    @JvmStatic external fun utimens(path: ByteArray, atime: Long, atimeNs: Long, mtime: Long, mtimeNs: Long): Int
    @JvmStatic external fun open(path: ByteArray, write: Boolean): Int
    @JvmStatic external fun sync(path: ByteArray): Int
    @JvmStatic external fun writing(path: ByteArray): Boolean
    @JvmStatic external fun remove(path: ByteArray, itself: Boolean)

    @JvmStatic external fun watchNew(): Int
    @JvmStatic external fun watchAdd(fd: Int, path: ByteArray): Int
    @JvmStatic external fun watchEnd(fd: Int, path: ByteArray): Int
    @JvmStatic external fun watchRead(fd: Int, ms: Int): ByteArray?
}
