package me.phie.tawc.launcher

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileDefaultsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun app(id: String, categories: String, types: String) = LauncherEntry(
        id = id, name = id, comment = "", exec = id, terminal = false, iconPath = "",
        browser = "WebBrowser" in categories,
        categories = categories.split(';'), mimeTypes = types.split(';'),
    )

    // As in Debian sid, 2026-12.
    private val firefox = app(
        "firefox", "Network;WebBrowser",
        "text/html;text/xml;application/xhtml+xml;application/xml;image/gif;image/jpeg;image/png;x-scheme-handler/http",
    )
    private val chromium = app("chromium", "Network;WebBrowser", "text/html;text/xml;x-scheme-handler/http")
    private val zen = app("zen", "Network;WebBrowser", "text/html;application/pdf;application/json")
    private val loupe = app("org.gnome.Loupe", "GNOME;GTK;Graphics;RasterGraphics;Viewer", "image/gif;image/jpeg;image/png;image/webp")
    private val papers = app("org.gnome.Papers", "GNOME;GTK;Office;Viewer;Graphics", "application/pdf;image/tiff")
    private val vlc = app("vlc", "AudioVideo;Player;Recorder", "video/mp4;audio/mpeg;x-scheme-handler/rtsp")
    private val files = app("org.gnome.Nautilus", "GNOME;GTK;Utility;Core;FileManager", "inode/directory;application/zip")

    @Test fun `viewers and players come before browsers`() {
        val d = FileDefaults.defaults(listOf(firefox, chromium, zen, loupe, papers, vlc, files))
        assertEquals("org.gnome.Loupe", d["image/png"])
        assertEquals("org.gnome.Loupe", d["image/webp"])
        assertEquals("org.gnome.Papers", d["application/pdf"])
        assertEquals("vlc", d["video/mp4"])
        assertEquals("org.gnome.Nautilus", d["inode/directory"])
    }

    @Test fun `web pages and links are left to the browser's settings`() {
        val d = FileDefaults.defaults(listOf(firefox, chromium, zen, vlc))
        assertFalse("text/html" in d)
        assertFalse("application/xhtml+xml" in d)
        assertFalse(d.keys.any { it.startsWith("x-scheme-handler/") })
    }

    @Test fun `a browser alone gets no line`() {
        assertEquals(emptyMap<String, String>(), FileDefaults.defaults(listOf(firefox, zen)))
    }

    @Test fun `editors don't take over from viewers, but do from browsers`() {
        val gimp = app("gimp", "Graphics;2DGraphics;RasterGraphics;GTK", "image/png;image/x-xcf")
        val draw = app("libreoffice-draw", "Office;FlowChart;Graphics", "application/pdf")
        assertEquals("org.gnome.Loupe", FileDefaults.defaults(listOf(gimp, loupe, firefox))["image/png"])
        assertEquals("org.gnome.Papers", FileDefaults.defaults(listOf(draw, papers))["application/pdf"])
        val noViewer = FileDefaults.defaults(listOf(firefox, gimp))
        assertEquals("gimp", noViewer["image/png"])
        assertFalse("nothing competes for it", "image/x-xcf" in noViewer)
    }

    @Test fun `an archive manager keeps archives`() {
        val roller = app("org.gnome.FileRoller", "GTK;GNOME;Utility;Archiving;Compression", "application/zip")
        assertFalse("application/zip" in FileDefaults.defaults(listOf(files, roller)))
    }

    @Test fun `shortcuts don't count`() {
        val shortcut = loupe.copy(id = "mine", source = LauncherEntry.Source.SHORTCUT)
        assertFalse("image/png" in FileDefaults.defaults(listOf(firefox, shortcut)))
    }

    @Test fun `the list follows the installed apps`() {
        val rootfs = tmp.newFolder()
        File(rootfs, "etc").mkdir()
        val list = File(rootfs, FileDefaults.FILE)
        assertTrue(FileDefaults.apply(rootfs, listOf(firefox, loupe)))
        assertTrue(list.readText().startsWith("${FileDefaults.MARKER}\n[Default Applications]\nimage/gif=org.gnome.Loupe.desktop\n"))
        assertFalse("unchanged", FileDefaults.apply(rootfs, listOf(firefox, loupe)))
        assertTrue(FileDefaults.apply(rootfs, listOf(firefox, loupe, vlc)))
        assertTrue("video/mp4=vlc.desktop\n" in list.readText())
        assertFalse("a failed scan", FileDefaults.apply(rootfs, emptyList()))
        assertTrue(list.exists())
        assertTrue(FileDefaults.apply(rootfs, listOf(firefox)))
        assertFalse(list.exists())
    }

    @Test fun `Android's apps go to TAWC`() {
        val rootfs = tmp.newFolder()
        File(rootfs, "etc").mkdir()
        val list = File(rootfs, FileDefaults.FILE)
        val roller = app("org.gnome.FileRoller", "GTK;Utility;Archiving", "application/zip;application/vnd.android.package-archive")
        FileDefaults.apply(rootfs, listOf(loupe, roller))
        assertFalse("android" in list.readText())
        File(rootfs, "usr/local/share/applications").mkdirs()
        File(rootfs, "usr/local/share/applications/me.phie.tawc.ApkInstaller.desktop").writeText("[Desktop Entry]\n")
        assertTrue(FileDefaults.apply(rootfs, listOf(loupe, roller)))
        assertTrue("application/vnd.android.package-archive=me.phie.tawc.ApkInstaller.desktop\n" in list.readText())
        assertTrue("application/x-android-app-bundle=me.phie.tawc.ApkInstaller.desktop\n" in list.readText())
    }

    @Test fun `a list that isn't ours stays`() {
        val rootfs = tmp.newFolder()
        val list = File(rootfs, FileDefaults.FILE)
        list.parentFile!!.mkdirs()
        list.writeText("[Default Applications]\nimage/png=gimp.desktop\n")
        assertFalse(FileDefaults.apply(rootfs, listOf(firefox, loupe)))
        assertTrue("gimp" in list.readText())
        assertFalse("no /etc, no list", FileDefaults.apply(tmp.newFolder(), listOf(firefox, loupe)))
    }
}
