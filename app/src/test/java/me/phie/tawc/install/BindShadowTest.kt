package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Files of a distro below its binds ([BindShadow]). */
class BindShadowTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rootfs get() = File(tmp.root, "distros/a/rootfs")
    private fun file(path: String, size: Int) = File(tmp.root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(size))
    }
    private fun bind(guest: String) = ExternalBind("/storage/x", guest)

    @Test
    fun countsFilesNotFolders() {
        file("distros/a/rootfs/root/Movies/a/1.mp4", 100)
        file("distros/a/rootfs/root/Movies/.hidden", 20)
        File(rootfs, "root/Movies/empty").mkdirs()
        File(rootfs, "root/Books/empty").mkdirs()
        assertEquals(BindShadow.Hidden(2, 120, synced = false), BindShadow.below(rootfs, "/root/Movies"))
        assertNull(BindShadow.below(rootfs, "/root/Books"))
        assertNull(BindShadow.below(rootfs, "/root/None"))
    }

    @Test
    fun syncthingsMarkerIsNoFile() {
        file("distros/a/rootfs/root/vault/.stfolder/syncthing-folder-1.txt", 90)
        assertEquals(BindShadow.Hidden(0, 0, synced = true), BindShadow.below(rootfs, "/root/vault"))
        assertEquals(emptyMap<ExternalBind, BindShadow.Hidden>(), BindShadow.all(rootfs, listOf(bind("/root/vault"))))
        file("distros/a/rootfs/root/vault/k.db", 5)
        assertEquals(BindShadow.Hidden(1, 5, synced = true), BindShadow.below(rootfs, "/root/vault"))
    }

    @Test
    fun aFileBelowTwoBindsCountsOnce() {
        file("distros/a/rootfs/root/D/1", 1)
        file("distros/a/rootfs/root/D/in/2", 2)
        val outer = bind("/root/D")
        val inner = bind("/root/D/in/")
        assertEquals(
            mapOf(outer to BindShadow.Hidden(1, 1, false), inner to BindShadow.Hidden(1, 2, false)),
            BindShadow.all(rootfs, listOf(outer, inner)),
        )
    }

    /** The bound folder itself, reached through a link, is not the distro's. */
    @Test
    fun linksAreNotFollowed() {
        file("storage/Movies/1.mp4", 100)
        File(rootfs, "root").mkdirs()
        val storage = File(tmp.root, "storage").toPath()
        Files.createSymbolicLink(File(rootfs, "root/Movies").toPath(), storage.resolve("Movies"))
        Files.createSymbolicLink(File(rootfs, "data").toPath(), storage)
        assertNull(BindShadow.below(rootfs, "/root/Movies"))
        assertNull(BindShadow.below(rootfs, "/data/Movies"))
        // A link in the folder is one small file.
        File(rootfs, "root/B").mkdirs()
        Files.createSymbolicLink(File(rootfs, "root/B/l").toPath(), storage)
        assertEquals(1L, BindShadow.below(rootfs, "/root/B")!!.files)
    }

    @Test
    fun theDistroItselfIsReachedThroughALink() {
        file("distros/a/rootfs/root/M/1", 3)
        Files.createSymbolicLink(File(tmp.root, "user0").toPath(), File(tmp.root, "distros").toPath())
        assertEquals(1L, BindShadow.below(File(tmp.root, "user0/a/rootfs"), "/root/M")!!.files)
    }
}
