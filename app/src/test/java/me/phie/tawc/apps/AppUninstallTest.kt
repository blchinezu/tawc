package me.phie.tawc.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AppUninstallTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun debianRootfs(): File {
        val root = tmp.newFolder("deb")
        val info = File(root, "var/lib/dpkg/info").apply { mkdirs() }
        File(info, "vlc.list").writeText("/.\n/usr/bin/vlc\n/usr/share/applications/vlc.desktop\n")
        File(info, "libreoffice-common.list").writeText("/usr/share/applications/libreoffice-startcenter.desktop\n")
        File(info, "dbus-x11:arm64.list").writeText("/usr/share/applications/dbus-thing.desktop\n/usr/share/doc/x.desktop.txt\n")
        File(root, "var/lib/dpkg/status").writeText("")
        return root
    }

    private fun zen() = CatalogApp(
        "zen", "Zen Browser", "", "browsers", null, emptyList(), emptyMap(), emptyMap(),
        setOf("debian", "arch", "remove"), listOf("/usr/local/share/applications/zen.desktop"),
    )

    @Test
    fun readsDpkgLists() {
        val owners = AppUninstall.dpkgOwners(File(debianRootfs(), "var/lib/dpkg/info"))
        assertEquals(
            mapOf(
                "/usr/share/applications/vlc.desktop" to "vlc",
                "/usr/share/applications/libreoffice-startcenter.desktop" to "libreoffice-common",
                "/usr/share/applications/dbus-thing.desktop" to "dbus-x11",
            ),
            owners,
        )
    }

    @Test
    fun readsPacmanLocalDb() {
        val local = tmp.newFolder("local")
        File(local, "vlc-3.0.21-12").apply { mkdirs() }.let {
            File(it, "desc").writeText("%NAME%\nvlc\n\n%VERSION%\n3.0.21-12\n")
            File(it, "files").writeText("%FILES%\nusr/\nusr/bin/vlc\nusr/share/applications/vlc.desktop\n\n%BACKUP%\n")
        }
        File(local, "glibc-2.42-1").apply { mkdirs() }.let {
            File(it, "desc").writeText("%NAME%\nglibc\n")
            File(it, "files").writeText("%FILES%\nusr/lib/libc.so.6\n")
        }
        assertEquals(mapOf("/usr/share/applications/vlc.desktop" to "vlc"), AppUninstall.pacmanOwners(local))
    }

    @Test
    fun picksCatalogAppThenPackageAndSkipsProtected() {
        val root = debianRootfs()
        val protected = listOf("dbus-x11")
        fun target(path: String) = AppUninstall.targetFor(root, "debian", path, listOf(zen()), protected)
        assertEquals(AppUninstall.Target.App("zen"), target("/usr/local/share/applications/zen.desktop"))
        assertEquals(AppUninstall.Target.Package("vlc"), target("/usr/share/applications/vlc.desktop"))
        assertNull(target("/usr/share/applications/dbus-thing.desktop"))
        assertNull(target("/root/.local/share/applications/mine.desktop"))
    }

    @Test
    fun cacheFollowsTheDatabase() {
        val root = debianRootfs()
        assertTrue("/usr/share/applications/vlc.desktop" in AppUninstall.desktopOwners(root, "debian"))
        File(root, "var/lib/dpkg/info/vlc.list").delete()
        val status = File(root, "var/lib/dpkg/status")
        status.setLastModified(status.lastModified() + 10_000)
        assertNull(AppUninstall.desktopOwners(root, "debian")["/usr/share/applications/vlc.desktop"])
    }

    @Test
    fun guestPathAcceptsTheCanonicalRootfs() {
        // Phone layout: the app's paths start at /data/user/0/<pkg>, a
        // symlink to /data/data/<pkg>, which the launcher scan reports.
        val data = tmp.newFolder("data", "pkg")
        File(data, "distros/d/rootfs/usr/share/applications").mkdirs()
        val user0 = File(tmp.root, "user0").toPath()
        Files.createSymbolicLink(user0, data.toPath())
        val rootfs = File(user0.toFile(), "distros/d/rootfs")
        val scanned = File(data.canonicalFile, "distros/d/rootfs/usr/share/applications/vlc.desktop").path
        assertEquals("/usr/share/applications/vlc.desktop", AppUninstall.guestPath(rootfs, scanned))
        assertEquals("/usr/share/applications/vlc.desktop", AppUninstall.guestPath(rootfs, "${rootfs.path}/usr/share/applications/vlc.desktop"))
        assertNull(AppUninstall.guestPath(rootfs, "/elsewhere/vlc.desktop"))
    }

    @Test
    fun readsListsTawcrootTurnedIntoHardlinks() {
        val distro = tmp.newFolder("distro")
        val info = File(distro, "rootfs/var/lib/dpkg/info").apply { mkdirs() }
        File(distro, "tawcroot/link").mkdirs()
        File(distro, "tawcroot/link/4242").writeText("/usr/share/applications/vlc.desktop\n")
        Files.createSymbolicLink(File(info, "vlc.list").toPath(), File("tawcroot:link:4242").toPath())
        assertEquals(mapOf("/usr/share/applications/vlc.desktop" to "vlc"), AppUninstall.dpkgOwners(info))
    }

    @Test
    fun commandRunsUninstallSh() {
        assertEquals(
            "bash /usr/share/tawc/apps/uninstall.sh debian package vlc dbus-x11 pipewire",
            AppUninstall.command("debian", AppUninstall.Target.Package("vlc"), listOf("dbus-x11", "pipewire")),
        )
        assertEquals(
            "bash /usr/share/tawc/apps/uninstall.sh arch app zen",
            AppUninstall.command("arch", AppUninstall.Target.App("zen"), listOf("base")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun commandRejectsOddNames() {
        AppUninstall.command("debian", AppUninstall.Target.Package("vlc; rm -rf /"), emptyList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun commandRejectsOptionLikeNames() {
        AppUninstall.command("arch", AppUninstall.Target.Package("-Rdd"), emptyList())
    }
}
