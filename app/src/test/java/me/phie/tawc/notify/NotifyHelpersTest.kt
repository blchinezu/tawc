package me.phie.tawc.notify

import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessInfo
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NotifyHelpersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() = GuestServices.resetForTest()

    @Test
    fun imageDataToArgb() {
        // 2x1 RGBA, then 1x2 RGB with a padded rowstride.
        val rgba = ImageData(2, 1, 8, true, 8, 4, byteArrayOf(1, 2, 3, 4, 10, 20, 30, 40))
        assertArrayEquals(intArrayOf(0x04010203, 0x280a141e), rgba.toArgb())
        val rgb = ImageData(1, 2, 4, false, 8, 3, byteArrayOf(1, 2, 3, 0, 4, 5, 6))
        assertArrayEquals(intArrayOf(0xff010203.toInt(), 0xff040506.toInt()), rgb.toArgb())
    }

    @Test
    fun imageDataRejectsBadInput() {
        assertNull(ImageData(2, 2, 8, true, 8, 4, ByteArray(10)).toArgb())
        assertNull(ImageData(1, 1, 2, true, 16, 4, ByteArray(8)).toArgb())
        assertNull(ImageData(1, 1, 4, false, 8, 4, ByteArray(4)).toArgb())
        assertNull(ImageData(2000, 1, 8000, true, 8, 4, ByteArray(8000)).toArgb())
        assertNull(ImageData.from(listOf(1, 2, 3)))
    }

    @Test
    fun guestPathsStayInside() {
        val rootfs = tmp.newFolder("rootfs")
        val share = tmp.newFolder("share")
        File(rootfs, "tmp").mkdirs()
        File(rootfs, "tmp/icon.png").writeText("x")
        File(rootfs, "tmp/a b.png").writeText("x")
        File(share, "icon.png").writeText("x")
        tmp.newFile("secret")
        assertEquals(File(rootfs, "tmp/icon.png").canonicalFile, GuestFiles.hostPath(rootfs, share, "/tmp/icon.png"))
        assertEquals(File(rootfs, "tmp/a b.png").canonicalFile, GuestFiles.hostPath(rootfs, share, "file:///tmp/a%20b.png"))
        assertEquals(File(share, "icon.png").canonicalFile, GuestFiles.hostPath(rootfs, share, "/usr/share/tawc/icon.png"))
        assertNull(GuestFiles.hostPath(rootfs, share, "/../secret"))
        assertNull(GuestFiles.hostPath(rootfs, share, "/tmp/../../secret"))
        assertNull(GuestFiles.hostPath(rootfs, share, "tmp/icon.png"))
        assertNull(GuestFiles.hostPath(rootfs, share, "/tmp"))
        assertNull(GuestFiles.hostPath(rootfs, share, "/tmp/missing.png"))
        assertNull(GuestFiles.percentDecode("%4"))
        assertEquals("é", GuestFiles.percentDecode("%C3%A9"))
    }

    private fun proc(pid: Int, parent: Int) = ProcessInfo(pid, parent, "d", null, "c", "", "", "", "", false)

    @Test
    fun servicesAndTheirChildrenDontCount() {
        val procs = listOf(proc(10, 1), proc(11, 10), proc(12, 11), proc(20, 1), proc(21, 20))
        assertEquals(procs, GuestServices.withoutServices(procs))
        GuestServices.add(10)
        assertEquals(listOf(20, 21), GuestServices.withoutServices(procs).map { it.pid })
        GuestServices.remove(10)
        assertEquals(5, GuestServices.withoutServices(procs).size)
    }

    @Test
    fun detachedHelpersDontCount() {
        fun named(pid: Int, name: String, command: String = name) =
            proc(pid, 1).copy(displayCommand = name, guestCommand = command)
        val procs = listOf(
            named(10, "gvfsd"), named(11, "gvfsd-metadata"), named(12, "gvfs-udisks2-volume-monitor"), named(13, "dconf-service"),
            named(14, "gpg-agent", "gpg-agent --homedir /etc/pacman.d/gnupg --use-standard-socket --daemon"),
            named(20, "gpg-agent", "gpg-agent --daemon"), named(21, "nautilus"), named(22, "bash"),
        )
        assertEquals(listOf(20, 21, 22), GuestServices.withoutServices(procs).map { it.pid })
    }
}
