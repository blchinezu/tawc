package me.phie.tawc.install

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * What lies in a distro's own folder below a bind: written before the
 * bind was there, or by a program that was running when it was added. The
 * distro doesn't see it, but it takes up space
 * (notes/external-binds.md "Files below a bind").
 */
object BindShadow {
    /** [synced]: Syncthing kept this folder, and would again without the bind ([files] may be 0 then). */
    data class Hidden(val files: Long, val bytes: Long, val synced: Boolean)

    /**
     * What a bind at [guestPath] hides, or would hide. Null: nothing.
     * Folders alone don't count (TAWC makes them), nor does what [others],
     * the distro's binds further down, hide. Walks the folder: not on the
     * main thread. Ends early, with null, when interrupted.
     */
    fun below(rootfs: File, guestPath: String, others: List<ExternalBind> = emptyList()): Hidden? {
        val root = try { rootfs.toPath().toRealPath() } catch (_: IOException) { return null }
        fun own(path: String): Path = root.resolve(path.trimStart('/')).normalize()
        val top = own(guestPath)
        // A link on the way may lead out of the distro, to the very folder that is bound.
        val real = try { top.toRealPath() } catch (_: IOException) { return null }
        if (real != top || top == root || !Files.isDirectory(top, LinkOption.NOFOLLOW_LINKS)) return null
        val marker = top.resolve(".stfolder")
        val apart = others.map { own(it.guestPath) }.filterTo(HashSet()) { it != top }
        var files = 0L
        var bytes = 0L
        var stopped = false
        Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir in apart || dir == marker) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Thread.currentThread().isInterrupted) {
                    stopped = true
                    return FileVisitResult.TERMINATE
                }
                files++
                bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, e: IOException) = FileVisitResult.CONTINUE
            override fun postVisitDirectory(dir: Path, e: IOException?) = FileVisitResult.CONTINUE
        })
        val synced = Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS)
        return if (stopped || (files == 0L && !synced)) null else Hidden(files, bytes, synced)
    }

    /** [below] for each of [binds]; those that hide no files are left out. */
    fun all(rootfs: File, binds: List<ExternalBind>): Map<ExternalBind, Hidden> =
        binds.mapNotNull { b -> below(rootfs, b.guestPath, binds)?.takeIf { it.files > 0 }?.let { b to it } }.toMap()
}
