package me.phie.tawc.apps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppUpkeepTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun rootfs(vararg files: String): File {
        val r = tmp.newFolder()
        for (f in files) File(r, f).apply { parentFile!!.mkdirs() }.writeText("")
        return r
    }

    private val deb = "usr/lib/aarch64-linux-gnu"

    @Test
    fun aBrowserWithoutCodecsNeedsIt() {
        for (b in listOf("opt/zen", "usr/lib/firefox", "usr/lib/firefox-esr")) {
            assertTrue(b, AppUpkeep.needed(rootfs("$b/libxul.so", "$deb/libavutil.so.61", "$deb/libnotify.so.4"), "debian"))
        }
        assertTrue(AppUpkeep.needed(rootfs("opt/zen/libxul.so", "usr/lib/libnotify.so.4"), "arch"))
    }

    @Test
    fun aBrowserWithoutLibnotifyNeedsIt() {
        assertTrue(AppUpkeep.needed(rootfs("opt/zen/libxul.so", "$deb/libavcodec.so.63"), "debian"))
        // Also where the codecs were set up before, by 1.47.0.
        assertTrue(AppUpkeep.needed(rootfs("opt/zen/libxul.so", "$deb/libavcodec.so.63", AppUpkeep.CODECS_FILE), "debian"))
        assertTrue(AppUpkeep.needed(rootfs("usr/lib/firefox/libxul.so"), "arch"))
    }

    @Test
    fun nothingToDoWithoutABrowserOrWithCodecs() {
        assertFalse(AppUpkeep.needed(rootfs(), "debian"))
        assertFalse(AppUpkeep.needed(rootfs("opt/zen/libxul.so", "$deb/libavcodec.so.63", "$deb/libnotify.so.4"), "debian"))
        assertFalse(AppUpkeep.needed(rootfs("opt/zen/libxul.so", "usr/lib/libavcodec.so.63", "usr/lib/libnotify.so.4"), "arch"))
        // Arch's firefox depends on ffmpeg.
        assertFalse(AppUpkeep.needed(rootfs("usr/lib/firefox/libxul.so", "usr/lib/libnotify.so.4"), "arch"))
    }

    @Test
    fun doneOnceItStaysTheUsersChoice() {
        assertFalse(AppUpkeep.needed(rootfs("opt/zen/libxul.so", AppUpkeep.CODECS_FILE, AppUpkeep.NOTIFICATIONS_FILE), "debian"))
    }

    @Test
    fun aRunThatWasCutOffIsFinished() {
        val r = rootfs("opt/zen/libxul.so", "$deb/libavcodec.so.63", "$deb/libnotify.so.4", AppUpkeep.RUNNING_FILE)
        assertTrue(AppUpkeep.needed(r, "debian"))
    }

    @Test
    fun filesWithoutItsThumbnailWrapperNeedsItButNoPackages() {
        val old = rootfs("usr/bin/nautilus")
        assertTrue(AppUpkeep.needed(old, "debian"))
        assertFalse(AppUpkeep.packagesNeeded(old, "debian"))
        assertFalse(AppUpkeep.needed(rootfs("usr/bin/nautilus", "usr/local/bin/nautilus"), "debian"))
    }
}
