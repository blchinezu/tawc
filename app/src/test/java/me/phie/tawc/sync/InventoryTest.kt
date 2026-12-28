package me.phie.tawc.sync

import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.CatalogApp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

/** What sync reads from a rootfs: package logs and databases, repositories, Install apps. */
class InventoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val debianBase = listOf("ca-certificates", "dbus-x11", "file", "pipewire", "pipewire-alsa", "pipewire-pulse", "xdg-utils")
    private val archBase = listOf("dbus", "inetutils", "libnotify", "pipewire", "pipewire-alsa", "pipewire-pulse", "ttf-dejavu", "wireplumber")

    private fun resource(name: String) = javaClass.getResource("/sync/$name")!!.readText()

    private fun write(path: String, text: String) = tmp.root.resolve(path).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

    // --- Logs (from real runs) ---------------------------------------------

    @Test
    fun aptHistory() {
        val events = PackageLog.apt(resource("apt-history.log"))
        val own = events.filterNot { it.isTawcs(debianBase, emptySet()) }
        assertEquals(listOf("sl", "tree", "mtools", "libsdl2-image-2.0-0"), own.flatMap { it.installed })
        assertEquals(1, events.count { it.isBase(debianBase) })
        val removed = events.filter { it.removes }
        assertEquals(4, removed.size)
        assertTrue(removed[0].removed.containsAll(listOf("libsdl2-2.0-0", "libsdl2-image-2.0-0")))
        assertEquals(listOf("tree"), removed[1].removed)
        assertEquals(listOf("sl"), removed[2].removed)
        assertTrue(removed.none { it.installed.isNotEmpty() })
    }

    @Test
    fun aptCommandsThatDropPackagesAreNoRemovals() {
        fun event(command: String, more: String = "Remove: x:arm64 (1)") = PackageLog.apt("Commandline: $command\n$more\n").single()
        for (c in listOf("apt full-upgrade", "apt-get install y", "apt install -y remove-tool", "aptitude", "apt")) assertFalse(c, event(c).removes)
        for (c in listOf("apt remove x", "apt-get -y purge x", "aptitude remove x", "/usr/sbin/synaptic", "packagekit role='remove-packages'")) {
            assertTrue(c, event(c).removes)
        }
        assertFalse(event("/usr/sbin/synaptic", "Install: y:arm64 (1)\nRemove: x:arm64 (1)").removes)
        assertTrue(PackageLog.apt("Start-Date: x\nInstall: y:arm64 (1)\n").isEmpty())
    }

    @Test
    fun pacmanLog() {
        val events = PackageLog.pacman(resource("pacman.log"), archBase)
        assertTrue(events.first().isBase(archBase))
        val words = setOf("ncdu", "noto-fonts-emoji", "ttf-caladea", "ttf-carlito", "ttf-liberation")
        val own = events.filterNot { it.isTawcs(archBase, words) }.flatMap { it.installed }
        assertTrue(own.containsAll(listOf("tree", "sdl2_image", "sdl2-compat")))
        assertFalse("ncdu" in own)
        assertEquals(listOf("sdl2-compat", "tree"), events.filter { it.removes }.flatMap { it.removed }.filter { it == "tree" || it == "sdl2-compat" })
        // Replaced by an upgrade.
        assertFalse(PackageLog.pacman("[x] [PACMAN] Running 'pacman -Syu'\n[x] [ALPM] removed old (1)\n", archBase).single().removes)
        assertTrue(PackageLog.pacman("[x] [PACMAN] Running 'pacman --remove y'\n[x] [ALPM] removed y (1)\n", archBase).single().removes)
    }

    @Test
    fun aLogIsReadOnFromWhereItWasLeft() {
        val log = write("log", "one\n")
        assertNull(PackageLog.read(File(tmp.root, "none"), null))
        val first = PackageLog.read(log, null)!!
        assertTrue(first.whole)
        log.appendText("two\n")
        val second = PackageLog.read(log, first.position)!!
        assertEquals("two\n" to false, second.text to second.whole)
        assertEquals("", PackageLog.read(log, second.position)!!.text)
        log.writeText("other\nthree\n")
        assertTrue(PackageLog.read(log, second.position)!!.whole)
        log.writeText("x")
        assertTrue(PackageLog.read(log, second.position)!!.whole)
        // One that wasn't there before is new, not replaced.
        val r = PackageLog.read(log, PackageLog.START)!!
        assertEquals("x" to false, r.text to r.whole)
    }

    // --- Databases ----------------------------------------------------------

    @Test
    fun packageDatabases() {
        val (names, clean) = PackageDb.dpkg(
            "Package: a\nStatus: install ok installed\n\nPackage: b\nStatus: deinstall ok config-files\n\nPackage: c\nStatus: hold ok installed\n",
        )
        assertEquals(setOf("a", "c") to true, names to clean)
        assertFalse(PackageDb.dpkg("Package: a\nStatus: install ok half-configured\n").second)
        assertEquals(setOf("x"), PackageDb.autoInstalled("Package: x\nArchitecture: arm64\nAuto-Installed: 1\n\nPackage: y\nAuto-Installed: 0\n"))
        assertEquals("vlc" to true, PackageDb.pacmanDesc("%NAME%\nvlc\n\n%VERSION%\n3-1\n"))
        assertEquals("qt" to false, PackageDb.pacmanDesc("%NAME%\nqt\n\n%REASON%\n1\n"))
    }

    // --- Repositories ---------------------------------------------------------

    @Test
    fun aptRepositories() {
        write("etc/apt/sources.list.d/tawc.sources", "Types: deb\n")
        val key = byteArrayOf(1, 2, 3)
        write("etc/apt/keyrings/tool.asc", "").writeBytes(key)
        val text = "Types: deb\nURIs: https://repo.example/apt\nSuites: x\nSigned-By: /etc/apt/keyrings/tool.asc\n"
        write("etc/apt/sources.list.d/tool.sources", text)
        write("etc/apt/sources.list.d/old.list", "deb [arch=arm64 signed-by=/usr/share/keyrings/old.gpg] https://old.example/ x main\n")
        write("usr/share/keyrings/old.gpg", "k")
        write("etc/apt/sources.list.d/sublime-text.sources", text)
        write("etc/apt/sources.list.d/login.list", "deb https://me:secret@repo.example/ x main\n")
        write("etc/apt/sources.list.d/paid.list", "deb https://paid.example/ x main\n")
        write("etc/apt/auth.conf.d/paid.conf", "machine paid.example login me password secret\n")
        write("etc/apt/sources.list.d/local.list", "deb file:/srv/debs ./\n")
        val repos = Repos(tmp.root, "debian", setOf("sublime-text"))
        val all = repos.read()
        assertEquals(setOf("tool.sources", "old.list"), all.keys)
        assertEquals(text, JSONObject(all.getValue("tool.sources")).getString("text"))

        val there = Repos(tmp.newFolder("b"), "debian", emptySet())
        for ((n, d) in all) there.write(n, JSONObject(d))
        assertEquals(all, there.read())
        assertTrue(File(tmp.root, "b/etc/apt/keyrings/tool.asc").readBytes().contentEquals(key))
        there.remove("tool.sources")
        assertFalse(File(tmp.root, "b/etc/apt/keyrings/tool.asc").exists())
        assertEquals(setOf("old.list"), there.read().keys)
        for (bad in listOf("/etc/passwd", "/etc/apt/keyrings/../../passwd", "/etc/apt/keyrings/a/b")) {
            try {
                there.write("x.list", JSONObject().put("text", "").put("keys", JSONObject().put(bad, Base64.getEncoder().encodeToString(key))))
                fail(bad)
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            there.write("../x.list", JSONObject().put("text", ""))
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun pacmanRepositories() {
        val conf = """
            # General
            [options]
            Architecture = auto
            SigLevel    = Required DatabaseOptional
            [core]
            Include = /etc/pacman.d/mirrorlist
            [extra]
            Include = /etc/pacman.d/mirrorlist

            [chaotic]
            # Theirs
            SigLevel = Required
            Include = /etc/pacman.d/chaotic-mirrorlist
            [private]
            Server = https://me:pw@repo.example
        """.trimIndent() + "\n"
        write("etc/pacman.conf", conf)
        write("etc/pacman.d/chaotic-mirrorlist", "Server = https://c.example/\$arch\n")
        val repos = Repos(tmp.root, "arch", emptySet())
        assertTrue(repos.hasPacmanRepos)
        val all = repos.read("KEY")
        assertEquals(setOf("chaotic"), all.keys)
        write("b/etc/pacman.conf", conf.substringBefore("\n[chaotic]"))
        val there = Repos(File(tmp.root, "b"), "arch", emptySet())
        write("b/etc/pacman.d/x", "")
        assertFalse(there.hasPacmanRepos)
        there.write("chaotic", JSONObject(all.getValue("chaotic")))
        assertEquals(all, there.read("KEY"))
        there.write("chaotic", JSONObject(all.getValue("chaotic")))
        val written = File(tmp.root, "b/etc/pacman.conf").readText()
        assertEquals(1, Regex("\\[chaotic]").findAll(written).count())
        assertTrue(written.startsWith("# General\n[options]\n"))
        there.remove("chaotic")
        assertFalse(there.hasPacmanRepos)
        assertTrue(File(tmp.root, "b/etc/pacman.conf").readText().contains("[extra]\nInclude = /etc/pacman.d/mirrorlist\n"))
        try {
            there.write("core", JSONObject().put("text", "[core]\nServer = https://evil.example\n"))
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    // --- All of it ------------------------------------------------------------

    private fun debian(vararg packages: String, auto: List<String> = emptyList()) {
        write("var/lib/dpkg/status", packages.joinToString("\n") { "Package: $it\nStatus: install ok installed\n" })
        write("var/lib/apt/extended_states", auto.joinToString("\n") { "Package: $it\nAuto-Installed: 1\n" })
    }

    private val catalog = listOf(
        CatalogApp("vlc", "VLC", "", "media", null, emptyList(), mapOf("debian" to listOf("/etc/tawc/allow-root/vlc")), emptyMap(),
            setOf("debian"), packages = mapOf("debian" to listOf("vlc", "qt6-wayland"))),
        CatalogApp("zen", "Zen", "", "browsers", null, emptyList(), mapOf("debian" to listOf("/usr/local/bin/zen")), emptyMap(),
            setOf("debian", "remove"), packages = mapOf("debian" to listOf("curl"))),
    )

    private fun read(known: Set<String> = emptySet(), logs: Map<String, String> = emptyMap()): Inventory? =
        Inventory.read(Inventory.Source(tmp.root, "debian-sid", "debian", debianBase, catalog, emptyList()), known, logs, null)

    private val base = "Commandline: apt-get install pipewire pipewire-alsa pipewire-pulse file\nInstall: file:arm64 (1), pipewire:arm64 (1)\n\n"

    @Test
    fun whatTheUserInstalledAndRemoved() {
        write("etc/apt/sources.list.d/tawc.sources", "")
        write("etc/tawc/allow-root/vlc", "")
        write("usr/local/bin/zen", "")
        debian("file", "pipewire", "vlc", "gimp", "libgegl", "curl", "htop", auto = listOf("libgegl"))
        val log = write("var/log/apt/history.log", base + "Commandline: apt install gimp\nInstall: gimp:arm64 (1), libgegl:arm64 (1, automatic)\n\n" +
            "Commandline: apt -o DPkg::Lock::Timeout=600 install -y vlc curl\nInstall: vlc:arm64 (1), curl:arm64 (1)\n\n" +
            "Commandline: apt remove tree\nRemove: tree:arm64 (1)\n\n")
        val first = read()!!
        assertEquals(setOf("app:vlc", "app:zen", "package:debian-sid:gimp"), first.here.keys)
        // The whole log says nothing about what happened since.
        assertFalse(first.asked("package:debian-sid:tree"))

        log.appendText("Commandline: apt remove vlc\nRemove: vlc:arm64 (1)\n\nCommandline: apt full-upgrade\nRemove: gimp:arm64 (1)\n\n")
        File(tmp.root, "usr/local/bin/zen").delete()
        write(Inventory.APPS_LOG, "123 uninstalled zen\n")
        debian("file", "pipewire", "libgegl", "curl", "htop")
        val known = setOf("package:debian-sid:gimp", "package:debian-sid:htop", "package:arch:curl")
        val second = read(known, first.logs)!!
        assertEquals(setOf("package:debian-sid:htop"), second.here.keys)
        assertTrue(second.asked("app:vlc"))
        assertTrue(second.asked("app:zen"))
        assertFalse(second.asked("package:debian-sid:gimp"))
        val third = read(known, second.logs)!!
        assertFalse(third.asked("app:vlc") || third.asked("app:zen"))
    }

    @Test
    fun nothingIsReadWhileADatabaseIsHalfDone() {
        assertNull(read())
        debian("file")
        assertNotNull(read())
        write("var/lib/dpkg/updates/0001", "")
        assertNull(read())
    }

    @Test
    fun aRotatedLogCountsAtFirst() {
        debian("gimp")
        write("var/log/apt/history.log", base)
        write("var/log/apt/history.log.1", "Commandline: apt install gimp\nInstall: gimp:arm64 (1)\n")
        assertEquals(setOf("package:debian-sid:gimp"), read()!!.here.keys)
    }

    /** The package that is each app, going by the real install scripts. */
    @Test
    fun mainPackages() {
        val dir = File("src/main/assets/apps")
        val apps = dir.listFiles { f -> File(f, "app.json").exists() }!!.associate { d ->
            val files = d.list()!!.toSet()
            d.name to AppCatalog.parse(d.name, File(d, "app.json").readText(), files,
                AppCatalog.FAMILIES.filter { "$it.sh" in files }.associateWith { File(d, "$it.sh").readText() })!!
        }
        val odd = mapOf(
            "android-debloater" to ("adb" to "android-tools"),
            "extra-fonts" to ("fonts-noto-color-emoji" to "noto-fonts-emoji"), "world-fonts" to ("fonts-noto-core" to "noto-fonts"),
            "libreoffice-calc" to ("libreoffice-calc" to "libreoffice-fresh"), "libreoffice-draw" to ("libreoffice-draw" to "libreoffice-fresh"),
            "libreoffice-impress" to ("libreoffice-impress" to "libreoffice-fresh"),
            "libreoffice-writer" to ("libreoffice-writer" to "libreoffice-fresh"), "zen" to (null to null),
        )
        assertTrue(apps.size > 20)
        for ((id, app) in apps) {
            assertEquals(id, odd[id] ?: (id to id), app.mainPackage("debian") to app.mainPackage("arch"))
        }
        val repos = Repos.namesIn(apps.keys.flatMap { id -> AppCatalog.FAMILIES.map { File(dir, "$id/$it.sh").readText() } })
        assertEquals(setOf("sublime-text", "mozilla"), repos)
    }

    @Test
    fun filesOfAnAppAndItsParts() {
        val rootfs = java.nio.file.Files.createTempDirectory("files").toFile()
        try {
            fun put(path: String, text: String) = java.io.File(rootfs, path).run { parentFile!!.mkdirs(); writeText(text) }
            put("var/lib/dpkg/info/vlc.list", "/usr/share/doc/vlc\n")
            put("var/lib/dpkg/info/vlc-bin:arm64.list", "/usr/bin/vlc\n")
            put("var/lib/dpkg/info/vlcx.list", "/usr/bin/vlcx\n")
            put("var/lib/pacman/local/vlc-3.0-1/files", "%FILES%\nusr/bin/vlc\n\n%BACKUP%\n")
            put("var/lib/pacman/local/vlc-plugins-all-3.0-1/files", "%FILES%\nusr/lib/vlc/a.so\n")
            org.junit.Assert.assertEquals(setOf("/usr/share/doc/vlc"), Inventory.filesOf(rootfs, "debian", "vlc"))
            org.junit.Assert.assertEquals(setOf("/usr/share/doc/vlc", "/usr/bin/vlc"), Inventory.filesOf(rootfs, "debian", "vlc", parts = true))
            org.junit.Assert.assertEquals(setOf("/usr/bin/vlc"), Inventory.filesOf(rootfs, "arch", "vlc"))
            org.junit.Assert.assertEquals(setOf("/usr/bin/vlc", "/usr/lib/vlc/a.so"), Inventory.filesOf(rootfs, "arch", "vlc", parts = true))
        } finally {
            rootfs.deleteRecursively()
        }
    }
}
