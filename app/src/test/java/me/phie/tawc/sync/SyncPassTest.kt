package me.phie.tawc.sync

import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.RemoteFolder
import me.phie.tawc.install.ExternalBind
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.LauncherMigration
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.lock.LockPassword
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.SshSlot
import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TestSeal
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
        val seal = TestSeal()
        var config = SyncConfig(name + "device", on = true, folder = GuestFolder("d", "/root/Sync"), share = "Work")
        val launcher = LauncherStore(
            { File(root, it) },
            object : LauncherMigration.Legacy {
                override fun exists(id: String) = true
                override fun read(id: String) = null
                override fun clear(id: String) {}
            },
            { emptyMap() }, { _, _, _ -> false }, seal,
        )
        var passphrase = Passphrase(RIGHT)
        val folders = FolderStore { File(root, it) }
        val lock = LockPassword(File(root, "lock-password"), rounds = 1000)
        val folder get() = SyncFolder(File(shared, config.share), config.device, passphrase, rounds = 1000)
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
                "d", config, files, folder, launcher, name, distro, clock, networks,
                { change -> change(settings, settingsAt).let { if (it != settings) pick(it) } },
                passphrase, passwordRounds = 1000, lock = { theirs -> lock.newest(theirs) { true } }, folders = folders,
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

        fun password(id: String, value: String?) {
            launcher.passwords("d").set(id, SshSecrets().with(false, SshSlot.MACHINE, ssh.direct, value))
            clock += 1000
            launcher.passwords("d").file.setLastModified(clock)
        }

        fun password(id: String): String? = launcher.passwords("d").get(id).get(false, SshSlot.MACHINE, ssh.direct)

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
    private val ssh = SshTile(SshRoute("ssh me@box"))
    private fun sshTile(name: String) = EntryFields(name = name, exec = ssh.plainCommand(), terminal = true, ssh = ssh)

    /** Everything that lies in the folder: written once more, a file isn't the same. */
    private fun Device.said() = shared.walkTopDown().filter { it.isFile }.associate { it.path to Json.hash(it.readBytes()) }

    private fun Device.waiting() = last!!.shut - passphrase.replaces

    /** What the user does on a device; false: the others have a different one. */
    private fun Device.type(text: String, replace: Boolean = false): Boolean {
        val new = passphrase.copy(text = text, replaces = emptySet())
        val fit = Passphrase.fit(text, SyncFolder(File(shared, config.share), config.device, new, 1000).read(), files.state(launcher.file("d")), config.device)
        if (fit.others.isNotEmpty() && !replace) return false
        passphrase = new.copy(replaces = fit.replaces)
        return true
    }

    /** What TAWC wrote before everything was encrypted. */
    private fun Device.plain() {
        val dir = File(shared, config.share)
        folder.read().files.single { it.device == config.device }.let { File(dir, "${config.device}.json").writeText(it.toJson()) }
        dir.walkTopDown().filter { it.name.endsWith(".tawc") }.toList().forEach { it.delete() }
        for (icon in listOf(png, png2)) File(dir, "icons/${Json.hash(icon)}.png").run { parentFile!!.mkdirs(); writeBytes(icon) }
    }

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
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
    }

    @Test
    fun groupsOfAppsReachTheOtherDevice() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:nas", tile("NAS")).withGroup("h1", "Home").inGroup(listOf("tawc:app:nas", "vlc"), "h1") }
        b.edit { e, _ -> e.withShortcut("tawc:app:own", tile("Own")).withGroup("h2", "Home").inGroup(listOf("tawc:app:own"), "h2").withGroup("websites", "Sites") }
        both(a, b)
        for (d in listOf(a, b)) {
            assertEquals(listOf("Home", "Sites", null, null), d.entries().allGroups.map { it.name })
            val home = d.entries().allGroups.first().id
            for (t in listOf("tawc:app:nas", "tawc:app:own", "vlc")) assertEquals("$t on ${d.name}", home, d.entries().fields(t)?.group)
        }
        // Made on both apart, later: one takes the tiles of the other.
        a.edit { e, _ -> e.withGroup("g9", "Games").inGroup(listOf("doom"), "g9") }
        b.edit { e, _ -> e.withGroup("g1", "Games").inGroup(listOf("chess"), "g1") }
        both(a, b, rounds = 3)
        for (d in listOf(a, b)) for (t in listOf("doom", "chess")) assertEquals("$t on ${d.name}", "g1", d.entries().fields(t)?.group)
        val before = a.said() to b.said()
        both(a, b)
        assertEquals(before, a.said() to b.said())
        // A store that is gone isn't a deletion.
        a.launcher.file("d").delete()
        both(a, b)
        assertEquals(b.entries().allGroups, a.entries().allGroups)
        assertEquals(listOf("g1", "h1", "websites", "programs", "terminals").toSet(), a.entries().allGroups.map { it.id }.toSet())
    }

    @Test
    fun nothingCanBeReadInTheFolder() {
        val a = Device("a")
        val b = Device("b")
        a.edit(png to "x") { e, f -> e.withShortcut("tawc:app:box", sshTile("Boxname").copy(iconFile = f)) }
        a.password("tawc:app:box", "hush")
        a.lock.set("1234", usedHere = true)
        both(a, b)
        assertEquals("hush", b.password("tawc:app:box"))
        val all = a.shared.walkTopDown().filter { it.isFile }.toList()
        assertEquals(3, all.size)
        for (f in all) {
            val text = f.readBytes().toString(Charsets.ISO_8859_1)
            for (word in listOf("Boxname", "hush", "me@box", "htop", "passphrase", "tile", "{", png.toString(Charsets.ISO_8859_1))) {
                assertFalse("$word in ${f.name}", word.length > 1 && word in text)
            }
            assertTrue(f.name, f.name.endsWith(".tawc"))
            assertFalse(f.name, Json.hash(png) in f.name)
        }
    }

    @Test
    fun anotherPassphraseTakesNothingAway() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:box", sshTile("Box")) }
        a.password("tawc:app:box", "hush")
        b.edit { e, _ -> e.withShortcut("tawc:app:own", tile("Own")) }
        b.passphrase = Passphrase("a wrong one")
        both(a, b)
        assertEquals(setOf("Box"), a.names())
        assertEquals(setOf("Own"), b.names())
        assertEquals("hush", a.password("tawc:app:box"))
        assertTrue(a.waiting().isNotEmpty() && b.waiting().isNotEmpty())
        assertTrue(b.last!!.devices.isEmpty())

        assertFalse(b.type("another wrong one"))
        assertTrue(b.type(RIGHT))
        both(b, a)
        for (d in listOf(a, b)) {
            assertEquals(d.name, setOf("Box", "Own"), d.names())
            assertEquals(d.name, "hush", d.password("tawc:app:box"))
            assertTrue(d.name, d.last!!.shut.isEmpty())
        }
        b.password("tawc:app:box", "other")
        both(b, a)
        assertEquals("other", a.password("tawc:app:box"))
        // Taken out on one, it is gone on both.
        a.password("tawc:app:box", null)
        both(a, b)
        assertNull(b.password("tawc:app:box"))
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
    }

    @Test
    fun aNewPassphraseForAllDevices() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:box", sshTile("Box")).withShortcut("tawc:app:two", sshTile("Two")) }
        a.password("tawc:app:box", "one")
        a.password("tawc:app:two", "two")
        both(a, b)
        assertEquals("one", b.password("tawc:app:box"))

        assertFalse(b.type("the second one"))
        assertTrue(b.type("the second one", replace = true))
        both(b, a)
        assertEquals(PasswordSync.State.SYNCED, b.last!!.passwords!!.state)
        assertTrue(b.last!!.shut.isNotEmpty() && b.waiting().isEmpty())
        assertTrue(a.waiting().isNotEmpty())
        // Changed on both sides meanwhile: the later one counts. What wasn't changed on this side is theirs.
        b.password("tawc:app:box", "from b")
        b.password("tawc:app:two", "b first")
        both(b, a)
        a.password("tawc:app:two", "a later")
        a.edit { e, _ -> e.withShortcut("tawc:app:new", tile("New")) }
        both(b, a)
        assertEquals("one", a.password("tawc:app:box"))
        assertEquals(setOf("Box", "Two"), b.names())
        // The right one is taken at once, though the passwords here still have the old one.
        assertTrue(a.type("the second one"))
        both(a, b, rounds = 3)
        for (d in listOf(a, b)) {
            assertEquals(d.name, "from b", d.password("tawc:app:box"))
            assertEquals(d.name, "a later", d.password("tawc:app:two"))
            assertEquals(d.name, setOf("Box", "Two", "New"), d.names())
            assertTrue(d.name, d.last!!.shut.isEmpty())
        }
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
    }

    @Test
    fun aDeviceAloneChangesItsPassphraseWithoutAQuestion() {
        val a = Device("a")
        a.edit { e, _ -> e.withShortcut("tawc:app:box", sshTile("Box")) }
        a.password("tawc:app:box", "one")
        a.sync()
        assertTrue(a.type("the second one"))
        a.sync()
        assertEquals("one", a.password("tawc:app:box"))
        assertEquals(PasswordSync.State.SYNCED, a.last!!.passwords!!.state)
        val b = Device("b").apply { passphrase = Passphrase("the second one") }
        both(b, a)
        assertEquals("one", b.password("tawc:app:box"))
    }

    @Test
    fun devicesUpdatedOneByOneMeetAgain() {
        val a = Device("a")
        val b = Device("b")
        a.edit(png to "x") { e, f -> e.withShortcut("tawc:app:x", tile("X").copy(iconFile = f)) }
        both(a, b)
        for (d in listOf(a, b)) d.plain()
        carry(a, b); carry(b, a)
        // Both changed something, and neither can see the other's new file yet.
        a.edit { e, _ -> e.withShortcut("tawc:app:a", tile("A")) }
        b.edit { e, _ -> e.withField("tawc:app:x", "name", "X2") }
        for (d in listOf(a, b)) {
            d.sync()
            assertFalse(d.name, d.last!!.joining)
            // All that was in there is known: none of it stays readable.
            assertEquals(d.name, listOf(true, true), File(d.shared, "Work").walkTopDown().filter { it.isFile }.map { it.name.endsWith(".tawc") }.toList())
        }
        assertEquals(setOf("X", "A"), a.names())
        both(a, b)
        for (d in listOf(a, b)) {
            assertEquals(d.name, setOf("X2", "A"), d.names())
            assertTrue(d.name, png.contentEquals(d.iconOf("tawc:app:x")))
        }
        // They end up with one key.
        assertEquals(1, File(a.shared, "Work").listFiles { f -> f.isFile }!!.map { ShareBox.header(it.readBytes())!!.salt }.toSet().size)
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
    }

    @Test
    fun plainFilesAreNeverBelieved() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        both(a, b)
        val evil = b.folder.read().files.first { it.device == "adevice" }.let { f ->
            f.copy(device = "evildevice", items = f.items.mapValues { (_, i) -> SyncItem(i.time + 1_000_000, "evildevice", null) } +
                (SyncKey.TILE + "new" to f.items.entries.first { it.key.startsWith(SyncKey.TILE) }.value))
        }
        val before = a.entries()
        for (name in listOf("evildevice.json", "bdevice.json", "evildevice.tawc")) File(a.shared, "Work/$name").writeText(evil.toJson())
        val saved = File(a.shared, "Work/bdevice.tawc").readBytes()
        both(a, b)
        assertEquals(before, a.entries())
        assertEquals(before, b.entries())
        assertEquals(listOf("b"), a.last!!.devices)
        // Something newer than what is here may be a device's that has yet to be updated.
        assertTrue(File(a.shared, "Work/evildevice.json").exists())
        assertTrue(saved.contentEquals(File(a.shared, "Work/bdevice.tawc").readBytes()))
    }

    @Test
    fun changedOrSwappedFilesAreNeverBelieved() {
        val a = Device("a")
        val b = Device("b")
        a.edit { e, _ -> e.withShortcut("tawc:app:x", tile("X")) }
        a.sync()
        val dir = File(b.shared, "Work").apply { mkdirs() }
        val good = File(a.shared, "Work/adevice.tawc").readBytes()
        fun seen(name: String, bytes: ByteArray): Int {
            val f = File(dir, name).apply { writeBytes(bytes) }
            return b.folder.read().files.size.also { f.delete() }
        }
        assertEquals(1, seen("adevice.tawc", good))
        assertEquals(1, seen("adevice.sync-conflict-20261229-1.tawc", good))
        assertEquals(0, seen("cdevice.tawc", good))
        for (at in listOf(0, 9, 14, 30, 40, 50, good.size - 1)) {
            assertEquals("byte $at", 0, seen("adevice.tawc", good.copyOf().also { it[at] = (it[at] + 1).toByte() }))
        }
        assertEquals(0, seen("adevice.tawc", good.copyOf(good.size - 1)))
        assertEquals(0, seen("adevice.tawc", ByteArray(0)))
        // Another distro's share, with the same passphrase.
        b.config = b.config.copy(share = "Personal")
        File(b.shared, "Personal").mkdirs()
        File(b.shared, "Personal/adevice.tawc").writeBytes(good)
        assertTrue(b.folder.read().files.isEmpty())
    }

    @Test
    fun theLockPasswordGoesAlong() {
        val a = Device("a")
        val b = Device("b")
        both(a, b)
        assertFalse(a.lock.isSet || b.lock.isSet)
        a.lock.set("1234", usedHere = true)
        both(a, b)
        assertTrue(b.lock.matches("1234"))
        assertFalse(b.lock.matches("1235"))
        b.lock.set("other", usedHere = false)
        both(a, b)
        assertTrue(a.lock.matches("other"))
        assertFalse(a.lock.matches("1234"))
        // Not by a mere look.
        File(b.root, "lock-password").delete()
        b.pass(dry = true)
        assertFalse(b.lock.isSet)
        b.sync()
        assertTrue(b.lock.matches("other"))
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
    }

    @Test
    fun passwordsGoWithTheirTile() {
        val a = Device("a")
        val b = Device("b")
        val c = Device("c")
        // Both had it before: what both have is one of the two, the same everywhere.
        for (d in listOf(a, b)) d.edit { e, _ -> e.withShortcut("tawc:app:box", sshTile("Box")) }
        a.password("tawc:app:box", "from a")
        b.password("tawc:app:box", "from b")
        both(a, b, rounds = 3)
        assertEquals("from a", b.password("tawc:app:box"))
        // A device without the key of its own keystore gets them again, and takes nothing away.
        b.seal.broken = true
        both(b, a)
        assertEquals("from a", a.password("tawc:app:box"))
        b.seal.broken = false
        assertEquals("from a", b.password("tawc:app:box"))
        // Deleted on a device that never had them.
        carry(a, c); c.sync()
        c.edit { e, _ -> e.withoutShortcut("tawc:app:box") }
        c.sync(); carry(c, a)
        both(a, b)
        assertFalse(b.launcher.passwords("d").file.exists() || a.launcher.passwords("d").file.exists())
        assertTrue(a.last!!.state.items.filterKeys { it.startsWith(SyncKey.PASSWORDS) }.values.all { it.deleted })
        assertEquals(PasswordSync.State.NONE, b.last!!.passwords!!.state)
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
        val before = a.said()
        both(a, b)
        assertEquals(before, a.said())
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
        val whole = icon.readBytes()
        icon.writeBytes(whole.copyOf(50))
        File(b.shared, "Work/halfdevice.tawc").writeBytes(File(b.shared, "Work/adevice.tawc").readBytes().copyOf(80))
        b.sync()
        assertEquals(setOf("X"), b.names())
        assertNull(b.iconOf("tawc:app:x"))
        assertTrue(b.last!!.iconsMissing)
        icon.writeBytes(whole)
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
        val copy = File(b.shared, "Work/adevice.sync-conflict-20261227-1.tawc")
        File(a.shared, "Work/adevice.tawc").copyTo(copy)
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
        File(a.shared, "Work/newdevice.tawc").writeBytes("TAWCSYNC".toByteArray() + byteArrayOf(3, 0))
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
        assertEquals(File(rootfs, "tmp/x"), GuestPaths.resolve(rootfs, listOf(bind), "/tmp/x", lasting = false)!!.dir)
        assertEquals(GuestPaths.Place(File(android, "a"), bind), at("/root/Downloads/a"))
        assertNull(at("/root/Sync")!!.bind)
    }

    @Test
    fun sharesAreTheFoldersWithDevicesInThem() {
        val a = Device("a")
        a.sync()
        File(a.shared, "Other").mkdirs()
        File(a.shared, ".stfolder").mkdirs()
        File(a.shared, "Photos").run { mkdirs(); File(this, "x.tawc").writeText("no"); File(this, "holiday.json").writeText("{}") }
        assertEquals(listOf("Work"), SyncFolder.shares(a.shared))
        // One that hasn't been updated yet is there to be picked as well.
        a.plain()
        assertEquals(listOf("Work"), SyncFolder.shares(a.shared))
    }

    @Test
    fun onlyOldIconsNobodyUsesGo() {
        val folder = SyncFolder(tmp.newFolder("icons"), "adevice", Passphrase(RIGHT), rounds = 1000)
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

    private companion object {
        const val RIGHT = "the right one"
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

    @Test fun remoteFoldersGoWithTheirTile() {
        val a = Device("a")
        val b = Device("b")
        a.launcher.update("d") { e, _ -> e.withShortcut("shortcut:box", EntryFields(name = "Box", ssh = SshTile(SshRoute("ssh box")))) }
        // Takes the id that the tile has on the other device.
        b.launcher.update("d") { e, _ -> e.withShortcut("shortcut:box", EntryFields(name = "Something", exec = "true")) }
        a.folders.update("d") { it + RemoteFolder("f1", "shortcut:box", "/srv", "/root/Srv", always = true) }
        a.sync()
        carry(a, b)
        b.sync()
        val wanted = b.last!!.folders!!.wanted!!.single()
        assertEquals("Box", b.launcher.load("d")!!.shortcuts.getValue(wanted.tile).name)
        assertFalse(wanted.tile == "shortcut:box")
        assertTrue(wanted.always)
    }
}
