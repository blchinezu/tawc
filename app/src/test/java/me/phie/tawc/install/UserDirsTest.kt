package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UserDirsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun rootfs(vararg dirs: String): File {
        val r = tmp.newFolder("rootfs")
        File(r, "root").mkdir()
        for (d in dirs) File(r, "root/$d").mkdirs()
        return r
    }

    private fun dirs(r: File) = File(r, "root/.config/user-dirs.dirs").readText()
    private fun marks(r: File) = File(r, "root/.config/gtk-3.0/bookmarks").readText()

    @Test
    fun existingStandardFoldersAndBindsAreListed() {
        val r = rootfs("Downloads", "Pictures", "DCIM")
        UserDirs.apply(r, listOf(
            ExternalBind("/storage/emulated/0", "/home/android"),
            ExternalBind("/", "/android", readOnly = true),
            ExternalBind("/storage/emulated/0/DCIM", "/root/DCIM"),
            ExternalBind("/storage/emulated/0/Pictures", "/root/Pictures"),
        ), "/storage/emulated/0")
        val d = dirs(r)
        assertTrue(d.contains("XDG_DOWNLOAD_DIR=\"\$HOME/Downloads\"\n"))
        assertTrue(d.contains("XDG_PICTURES_DIR=\"\$HOME/Pictures\"\n"))
        assertFalse(d.contains("XDG_DOCUMENTS_DIR"))
        assertEquals(
            "file:///root/Downloads\nfile:///root/Pictures\nfile:///home/android Android storage\n" +
                "file:///android Android\nfile:///root/DCIM\n",
            marks(r),
        )
    }

    @Test
    fun nothingWrittenWithoutFolders() {
        val r = rootfs()
        UserDirs.apply(r, emptyList())
        assertFalse(File(r, "root/.config/user-dirs.dirs").exists())
        assertFalse(File(r, "root/.config/gtk-3.0/bookmarks").exists())
    }

    @Test
    fun userLinesStayAndRemovedBindsGo() {
        val r = rootfs("Documents")
        File(r, "root/.config/gtk-3.0").mkdirs()
        File(r, "root/.config/gtk-3.0/bookmarks").writeText("file:///srv Mine\n")
        File(r, "root/.config/user-dirs.dirs").writeText("XDG_DOCUMENTS_DIR=\"\$HOME/Docs\"\n")
        UserDirs.apply(r, listOf(ExternalBind("/storage/emulated/0/Movies", "/media/films")))
        assertEquals("XDG_DOCUMENTS_DIR=\"\$HOME/Docs\"\n", dirs(r))
        assertEquals("file:///srv Mine\nfile:///root/Documents\nfile:///media/films\n", marks(r))
        UserDirs.apply(r, emptyList())
        assertEquals("file:///srv Mine\nfile:///root/Documents\n", marks(r))
    }

    @Test
    fun aDeletedBookmarkIsNotAddedAgain() {
        val r = rootfs("Music")
        UserDirs.apply(r, emptyList())
        assertEquals("file:///root/Music\n", marks(r))
        File(r, "root/.config/gtk-3.0/bookmarks").writeText("")
        UserDirs.apply(r, emptyList())
        assertEquals("", marks(r))
    }

    @Test
    fun aGoneFolderLeavesUserDirs() {
        val r = rootfs("Videos")
        UserDirs.apply(r, emptyList())
        assertTrue(dirs(r).contains("XDG_VIDEOS_DIR"))
        File(r, "root/Videos").delete()
        UserDirs.apply(r, emptyList())
        assertFalse(dirs(r).contains("XDG_VIDEOS_DIR"))
        assertEquals("", marks(r))
    }

    @Test
    fun unchangedInputWritesNothing() {
        val (text, added) = UserDirs.bookmarks("file:///root/Music\n", setOf("file:///root/Music"), listOf("file:///root/Music" to null))
        assertNull(text)
        assertEquals(setOf("file:///root/Music"), added)
    }

    @Test
    fun urisAreEncoded() = assertEquals("file:///root/My%20Files", UserDirs.uri("/root/My Files"))
}
