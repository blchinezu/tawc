package me.phie.tawc.sync

import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.install.ExternalBind
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.LauncherMigration
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.zerotier.ZtNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Whole devices in folders of their own, with a sync folder each and something that copies between those. */
class SyncPassTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var clock = 1_700_000_000_000L

    private inner class Device(val name: String, val distro: String = "debian-sid") {
        val root = tmp.newFolder(name)
        val shared = File(root, "sync").apply { mkdirs() }
        val rootfs = File(root, "d/rootfs").apply { mkdirs() }
        val files = SyncFiles(File(root, "d/sync"))
        var config = SyncConfig(name + "device", on = true, folder = GuestFolder("d", "/root/Sync"), share = "Work")
        val launcher = LauncherStore(
            { File(root, it) },
            object : LauncherMigration.Legacy {
                override fun exists(id: String) = true
                override fun read(id: String) = null
                override fun clear(id: String) {}
            },
            { emptyMap() }, { _, _, _ -> false },
        )
        var networks: List<ZtNetwork>? = emptyList()
        var settings = DistroSettings()
            private set
        private var settingsAt = 0L

        fun pick(new: DistroSettings) {
            clock += 1000
            settings = new
            settingsAt = clock
        }

        val installed = linkedSetOf("file", "pipewire")
        var last: SyncPass.Result? = null

        init {
            write("var/log/apt/history.log", "Commandline: apt-get install file pipewire a b c\nInstall: file:arm64 (1), pipewire:arm64 (1)\n\n")
            status()
        }

        fun write(path: String, text: String, append: Boolean = false) = File(rootfs, path).run {
            parentFile!!.mkdirs()
            if (append) appendText(text) else writeText(text)
        }

        private fun status() = write("var/lib/dpkg/status", installed.joinToString("\n") { "Package: $it\nStatus: install ok installed\n" })

        fun apt(install: String? = null, remove: String? = null) {
            install?.let {
                installed += it
                write("var/log/apt/history.log", "Commandline: apt install $it\nInstall: $it:arm64 (1)\n\n", append = true)
            }
            remove?.let {
                installed -= it
                write("var/log/apt/history.log", "Commandline: apt remove $it\nRemove: $it:arm64 (1)\n\n", append = true)
            }
            status()
        }

        fun edit(icon: Pair<ByteArray, String>? = null, change: (LauncherEntries, String?) -> LauncherEntries) {
            launcher.update("d", icon, change)
            clock += 1000
            launcher.file("d").setLastModified(clock)
        }

        fun pass(dry: Boolean = false): SyncPass.Result {
            clock += 1000
            val source = Inventory.Source(rootfs, distro, "debian", listOf("file", "pipewire"), emptyList(), emptyList())
            return SyncPass(
                "d", config, files, SyncFolder(File(shared, config.share)), launcher, name, distro, clock, networks,
                { change -> change(settings, settingsAt).let { if (it != settings) pick(it) } },
            ) { known, logs -> Inventory.read(source, known, logs, null) }.run(dry).also { if (!dry) last = it }
        }

        /** A pass, and what TAWC then does about the rest. */
        fun sync() {
            val r = pass()
            for (j in r.apps!!.jobs) {
                if (j.install) installed += j.name else installed -= j.name
                val s = files.state(launcher.file("d"))!!
                files.save(s.copy(applied = s.applied + (j.key to Applied(version = j.item.version, hash = if (j.install) AppSync.hashOf(j.item.data!!) else null))))
            }
            r.networks?.let { wanted ->
                networks = ZtSync.plan(networks!!, "d", wanted).next
                val s = files.state(launcher.file("d"))!!
                files.save(s.copy(applied = s.applied + (SyncKey.ZEROTIER to ZtSync.appliedNow(networks!!, s.items.getValue(SyncKey.ZEROTIER)))))
            }
            if (r.apps!!.jobs.isNotEmpty()) status()
        }

        fun entries() = launcher.load("d")!!
        fun names() = entries().shortcuts.values.map { it.name }.toSet()
        fun iconOf(id: String): ByteArray? = entries().fields(id)?.iconFile?.let { File(launcher.iconsDir("d"), it).readBytes() }
    }

    /** Copies what is newer or missing, as Syncthing does with a folder that never conflicts. */
    private fun carry(from: Device, to: Device) {
        from.shared.walkTopDown().filter { it.isFile }.forEach { f ->
            val t = File(to.shared, f.relativeTo(from.shared).path)
            if (t.name.startsWith(to.config.device)) return@forEach
            t.parentFile!!.mkdirs()
            f.copyTo(t, overwrite = true)
        }
    }

    private fun both(a: Device, b: Device, rounds: Int = 2) = repeat(rounds) {
        a.sync(); carry(a, b); b.sync(); carry(b, a)
    }

    private val png = byteArrayOf(1, 2, 3, 4)
    private val png2 = byteArrayOf(5, 6)
    private fun tile(name: String) = EntryFields(name = name, exec = "true")

    @Test
    fun everythingReachesTheOtherDeviceAndBack() {
        val a = Device("a")
        val b = Device("b")
        a.edit(png to "site") { e, f -> e.withShortcut("tawc:app:site", tile("Site").copy(iconFile = f)).withField("vlc", "hidden", true) }
        a.apt(install = "htop")
        a.networks = listOf(ZtNetwork("a".repeat(16), routeAll = true, distros = setOf("d")))
        b.edit { e, _ -> e.withShortcut("tawc:app:own", tile("Own")) }
        both(a, b)
        for (d in listOf(a, b)) {
            assertEquals(d.name, setOf("Site", "Own"), d.names())
            assertTrue(d.entries().isHidden("vlc"))
            assertTrue(png.contentEquals(d.iconOf("tawc:app:site")))
            assertTrue("htop" in d.installed)
            assertEquals(listOf("a".repeat(16)), d.networks!!.map { it.id })
            assertTrue(d.networks!!.single().routeAll)
        }
        assertEquals(listOf("b"), a.last!!.devices)

        b.edit(png2 to "site") { e, f -> e.withField("tawc:app:site", "iconFile", f).withoutShortcut("tawc:app:own").withField("vlc", "hidden", null) }
        b.apt(remove = "htop")
        b.networks = emptyList()
        both(a, b)
        assertEquals(setOf("Site"), a.names())
        assertTrue(png2.contentEquals(a.iconOf("tawc:app:site")))
        assertFalse(a.entries().isHidden("vlc") || "htop" in a.installed || a.networks!!.isNotEmpty())
        // Nothing left to do or say.
        val before = a.shared.walkTopDown().filter { it.isFile }.associate { it.path to it.readText() }
        both(a, b)
        assertEquals(before, a.shared.walkTopDown().filter { it.isFile }.associate { it.path to it.readText() })
    }

    @Test
    fun theDistrosSettingsGoBothWays() {
        val a = Device("a")
        val b = Device("b")
        both(a, b)
        assertFalse(SyncKey.SETTINGS in a.files.state(a.launcher.file("d"))!!.items)
        a.pick(DistroSettings(BatterySettings(background = PowerMode.THROTTLED, afterMinutes = 30), blurRecents = true))
        both(a, b)
        assertEquals(a.settings, b.settings)
        b.pick(DistroSettings(BatterySettings(afterMinutes = 5)))
        both(a, b)
        assertEquals(DistroSettings(BatterySettings(afterMinutes = 5)), a.settings)
        // Back to the defaults.
        a.pick(DistroSettings())
        both(a, b)
        assertEquals(DistroSettings(), b.settings)
        val before = a.shared.walkTopDown().filter { it.isFile }.associate { it.path to it.readText() }
        both(a, b)
        assertEquals(before, a.shared.walkTopDown().filter { it.isFile }.associate { it.path to it.readText() })
    }

    @Test
    fun aDeviceWhoseTawcDidntSyncSettingsYetGetsThem() {
        val a = Device("a")
        val b = Device("b")
        a.pick(DistroSettings(BatterySettings(afterMinutes = 30)))
        b.pick(DistroSettings(BatterySettings(afterMinutes = 10, forceClose = true)))
        both(a, b)
        // As the older one left it: passed on, and nothing done about it.
        for (d in listOf(a, b)) d.files.state(d.launcher.file("d"))!!.let { d.files.save(it.copy(applied = it.applied - SyncKey.SETTINGS)) }
        b.pick(DistroSettings(BatterySettings(onlyOnBattery = true)))
        both(b, a)
        assertEquals(a.settings, b.settings)
        assertEquals(BatterySettings(afterMinutes = 30, forceClose = true, onlyOnBattery = true), a.settings.battery)
    }

    @Test
    fun aLookBeforeTheFirstSyncWritesNothing() {
        val a = Device("a")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        a.apt(install = "htop")
        a.pick(DistroSettings(BatterySettings(afterMinutes = 30)))
        a.sync()
        val b = Device("b")
        b.edit { e, _ -> e.withShortcut("tawc:app:y", tile("Y")) }
        carry(a, b)
        val entries = b.launcher.file("d").readText()
        val folder = b.shared.walkTopDown().toList()
        val r = b.pass(dry = true)
        assertTrue(r.joining)
        assertEquals(listOf("X"), r.tiles!!.added)
        assertEquals(listOf("Y"), r.tiles!!.sent)
        assertEquals(listOf("htop"), r.apps!!.jobs.map { it.name })
        assertTrue(r.settings!!.changed && !r.settings!!.sent)
        assertEquals(DistroSettings(), b.settings)
        assertEquals(entries, b.launcher.file("d").readText())
        assertEquals(folder, b.shared.walkTopDown().toList())
        assertNull(b.files.state(b.launcher.file("d")))
    }

    @Test
    fun anEmptiedFolderRemovesNothing() {
        val a = Device("a")
        a.edit(png to "x") { e, f -> e.withShortcut("tawc:app:x", tile("X").copy(iconFile = f)) }
        a.apt(install = "htop")
        a.sync()
        a.shared.listFiles()!!.forEach { it.deleteRecursively() }
        a.sync()
        assertEquals(setOf("X"), a.names())
        assertTrue("htop" in a.installed)
        // And all of it is there again, the icon too.
        val b = Device("b")
        carry(a, b)
        b.sync()
        assertEquals(setOf("X"), b.names())
        assertTrue(png.contentEquals(b.iconOf("tawc:app:x")))
    }

    @Test
    fun turnedOffAndOnAgainNothingIsRemoved() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")).withShortcut("tawc:app:y", tile("Y")) }
        both(a, b)
        b.files.forget()
        a.edit { e, _ -> e.withoutShortcut("tawc:app:x") }
        b.edit { e, _ -> e.withoutShortcut("tawc:app:y") }
        a.sync(); carry(a, b)
        both(b, a)
        assertEquals(setOf("X", "Y"), a.names())
        assertEquals(setOf("X", "Y"), b.names())
    }

    @Test
    fun cutOffAroundWritingTheTiles() {
        val a = Device("a")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        a.sync()
        // Before the store was written: the announced state is dropped, nothing counts as deleted.
        val b = Device("b")
        carry(a, b)
        b.sync()
        val done = b.files.state(b.launcher.file("d"))!!
        val c = Device("c")
        carry(a, c)
        c.files.ahead(done, "something never written")
        c.sync(); carry(c, a); a.sync()
        assertEquals(setOf("X"), a.names())
        // After it: the tile isn't taken for a new one.
        val d = Device("e")
        carry(a, d)
        d.launcher.edit("d") { s ->
            val next = s.entries.withShortcut("tawc:app:x", tile("X"))
            val item = a.files.state(a.launcher.file("d"))!!.items.entries.single { it.key.startsWith("tile:") }
            val hash = a.files.state(a.launcher.file("d"))!!.applied.getValue(item.key).hash
            d.files.ahead(
                SyncState(d.config.place, mapOf(item.key to item.value), mapOf(item.key to Applied(item.value.version, hash, "tawc:app:x"))), next.toJson(),
            )
            s.write(next)
        }
        d.sync(); carry(d, a); a.sync()
        assertEquals(1, a.entries().shortcuts.size)
        assertEquals(1, d.entries().shortcuts.size)
    }

    @Test
    fun aLostStoreIsFilledAgain() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        both(a, b)
        b.launcher.file("d").delete()
        both(b, a)
        assertEquals(setOf("X"), a.names())
        assertEquals(setOf("X"), b.names())
    }

    @Test
    fun aHalfArrivedFolderIsFinishedLater() {
        val a = Device("a")
        val b = Device("b")
        a.edit(png to "x") { e, f -> e.withShortcut("tawc:app:x", tile("X").copy(iconFile = f)) }
        a.sync(); carry(a, b)
        val icon = File(b.shared, "Work/icons").listFiles()!!.single()
        icon.writeBytes(byteArrayOf(1))
        File(b.shared, "Work/half.json").writeText("{\"format\": 1, \"dev")
        b.sync()
        assertEquals(setOf("X"), b.names())
        assertNull(b.iconOf("tawc:app:x"))
        assertTrue(b.last!!.iconsMissing)
        icon.writeBytes(png)
        b.sync(); carry(b, a); a.sync()
        assertTrue(png.contentEquals(b.iconOf("tawc:app:x")))
        assertTrue(png.contentEquals(a.iconOf("tawc:app:x")))
        assertFalse(b.last!!.iconsMissing)
    }

    @Test
    fun aConflictCopyIsReadAndCleanedUp() {
        val a = Device("a")
        val b = Device("b")
        both(a, b)
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        a.sync()
        val copy = File(b.shared, "Work/adevice.sync-conflict-20261227-1.json")
        File(a.shared, "Work/adevice.json").copyTo(copy)
        b.sync()
        assertEquals(setOf("X"), b.names())
        copy.copyTo(File(a.shared, "Work/${copy.name}"))
        a.sync()
        assertFalse(File(a.shared, "Work/${copy.name}").exists())
        assertTrue(copy.exists())
    }

    @Test
    fun aNewerFormatStopsNothingElse() {
        val a = Device("a")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        a.sync()
        File(a.shared, "Work/newdevice.json").writeText("{\"format\": 2}")
        val r = a.pass()
        assertTrue(r.tooNew)
        assertEquals(setOf("X"), a.names())
    }

    @Test
    fun anotherKindOfDistroPassesOnWhatItCantUse() {
        val a = Device("a")
        val arch = Device("m", "arch")
        a.apt(install = "htop")
        both(a, arch)
        assertFalse("htop" in arch.installed)
        val c = Device("c")
        carry(arch, c)
        c.sync()
        assertTrue("htop" in c.installed)
    }

    // --- The folder ------------------------------------------------------------

    @Test
    fun guestPathsAreFollowedAsTheGuestDoes() {
        val rootfs = tmp.newFolder("guest")
        val android = tmp.newFolder("android")
        File(rootfs, "root/Sync").mkdirs()
        Files.createSymbolicLink(File(rootfs, "root/abs").toPath(), File("/root/Sync").toPath())
        Files.createSymbolicLink(File(rootfs, "root/rel").toPath(), File("../root/Sync").toPath())
        Files.createSymbolicLink(File(rootfs, "root/loop").toPath(), File("loop").toPath())
        val bind = ExternalBind(android.path, "/root/Downloads")
        fun at(p: String) = GuestPaths.resolve(rootfs, listOf(bind), p)
        assertEquals(File(rootfs, "root/Sync"), at("/root/Sync/")!!.dir)
        assertEquals(File(rootfs, "root/Sync/x"), at("/root/abs/x")!!.dir)
        assertEquals(File(rootfs, "root/Sync"), at("/root/rel")!!.dir)
        assertEquals(File(rootfs, "root"), at("/root/../../root")!!.dir)
        assertNull(at("/root/loop"))
        assertNull(at("root"))
        for (p in listOf("/proc/1", "/tmp/x", "/run", "/dev/shm")) assertNull(p, at(p))
        assertEquals(GuestPaths.Place(File(android, "a"), bind), at("/root/Downloads/a"))
        assertNull(at("/root/Sync")!!.bind)
    }

    @Test
    fun sharesAreTheFoldersWithDevicesInThem() {
        val a = Device("a")
        a.sync()
        File(a.shared, "Other").mkdirs()
        File(a.shared, ".stfolder").mkdirs()
        assertEquals(listOf("Work"), SyncFolder.shares(a.shared))
    }

    @Test
    fun onlyOldIconsNobodyUsesGo() {
        val folder = SyncFolder(tmp.newFolder("icons"))
        val hash = Json.hash(png)
        folder.putIcon(hash) { png }
        folder.putIcon(Json.hash(png2)) { png }  // Not what it says.
        assertNotNull(folder.icon(hash))
        assertNull(folder.icon(Json.hash(png2)))
        assertNull(folder.icon("../../etc/passwd"))
        val now = System.currentTimeMillis()
        folder.dropIcons(emptySet(), now)
        assertNotNull(folder.icon(hash))
        folder.dropIcons(setOf(hash), now + 40L * 24 * 3600 * 1000)
        assertNotNull(folder.icon(hash))
        folder.dropIcons(emptySet(), now + 40L * 24 * 3600 * 1000)
        assertNull(folder.icon(hash))
    }

    // --- Reports of runs ---------------------------------------------------------

    @Test
    fun reports() {
        val r = RunReport("stage download\nstage install\nbegin pkg:ncdu\nok pkg:ncdu\nbegin pkg:no\nunavailable pkg:no\nfailed pkg:no\nremoves vlc a b\nbegin vlc\nstage download\ntakes x y\n")
        assertTrue(r.downloading)
        assertEquals("vlc", r.current)
        assertEquals(setOf("pkg:ncdu"), r.ok)
        assertEquals(setOf("pkg:no"), r.unavailable)
        assertEquals(mapOf("vlc" to listOf("a", "b")), r.removes)
        assertEquals(listOf("x", "y"), r.takes)
        assertFalse(RunReport("").downloading)
    }
}
