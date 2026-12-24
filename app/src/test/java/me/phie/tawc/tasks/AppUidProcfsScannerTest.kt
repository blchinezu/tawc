package me.phie.tawc.tasks

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.random.Random

class AppUidProcfsScannerTest {

    private class Proc(
        val cwd: String?,
        val cmdline: String,
        val parent: Int = OWN,
        val comm: String = "x",
        val exe: String? = TAWCROOT,
        val maps: String = "",
    )

    /**
     * Recorded processes; counts the maps it hands out. [unreadable]:
     * files such as `200/stat` that can't be read.
     */
    private open class FakeProc(val procs: Map<Int, Proc>, val unreadable: Set<String> = emptySet()) : ProcFs {
        val mapsRead = ArrayList<Int>()
        val pidsAsked = LinkedHashSet<Int>()

        override fun pids() = procs.keys.sorted()
        override fun link(pid: Int, name: String): String? {
            pidsAsked += pid
            if ("$pid/$name" in unreadable) return null
            return when (name) {
                "cwd" -> procs[pid]?.cwd
                "exe" -> procs[pid]?.exe
                "root" -> if (procs[pid]?.exe != null) "/" else null
                else -> null
            }
        }
        override fun small(pid: Int, name: String): String? = procs[pid]?.takeIf { "$pid/$name" !in unreadable }?.let {
            when (name) {
                "comm" -> it.comm + "\n"
                "cmdline" -> it.cmdline.replace(' ', '\u0000') + "\u0000"
                "stat" -> "$pid (${it.comm}) S ${it.parent} $pid $pid 0 -1"
                else -> null
            }
        }
        override fun maps(pid: Int): InputStream? {
            mapsRead += pid
            if ("$pid/maps" in unreadable) return null
            return procs[pid]?.maps?.byteInputStream()
        }
    }

    private fun pairs(known: Array<out String>) = known.map { "$DISTROS/$it/rootfs" to it }

    private fun slots(known: Array<out String>) = AppUidProcfsScanner.OrphanPattern(DISTROS, known.toSet())

    private fun scan(proc: FakeProc, vararg known: String) =
        AppUidProcfsScanner.scan(pairs(known), slots(known), OWN, proc = proc)

    private fun busy(proc: FakeProc, vararg known: String) =
        AppUidProcfsScanner.busy(pairs(known), slots(known), OWN, proc)

    /** What the distro lock went by up to 1.49.0. */
    private fun busy149(proc: FakeProc, vararg known: String) =
        GuestServices.withoutServices(ProcfsScanner149(proc).scan(pairs(known), slots(known), OWN))
            .mapNotNull { it.ownerInstallId }.toSet()

    @After
    fun tearDown() = GuestServices.resetForTest()

    private val nautilusMaps = javaClass.getResource("/proc/nautilus.maps")!!.readText()

    @Test
    fun ipcHelpersAreFoundByName() {
        val proc = FakeProc(
            mapOf(
                OWN to Proc("/", "me.phie.tawc", parent = ZYGOTE),
                200 to Proc("$DISTROS/test/rootfs/root", "grep tawcroot-ipc --ipc-broker", comm = "grep"),
                201 to Proc("/", "tawcroot-ipc --ipc-broker 5", exe = "/data/app/x/lib/arm64/libtawcroot.so"),
            ),
        )
        assertEquals(listOf(201), AppUidProcfsScanner.ipcHelpers(proc))
        assertEquals(listOf(200), scan(proc, "test").map { it.pid })
    }

    @Test
    fun linksAnswerWithoutTheMaps() {
        val proc = FakeProc(
            mapOf(
                OWN to Proc("/", "me.phie.tawc", parent = ZYGOTE),
                200 to Proc("$DISTROS/test/rootfs/root", "nautilus --new-window", comm = "nautilus", maps = nautilusMaps),
                201 to Proc("$DISTROS/gone/rootfs (deleted)", "sleep 100", parent = 200),
            ),
        )
        val (nautilus, sleep) = scan(proc, "test")
        assertEquals("test", nautilus.ownerInstallId)
        assertEquals("nautilus --new-window", nautilus.guestCommand)
        assertEquals("nautilus", nautilus.displayCommand)
        assertEquals("/root", nautilus.cwd)
        assertEquals(OWN, nautilus.parentPid)
        assertEquals("gone", sleep.orphanRootfsId)
        assertEquals("/", sleep.cwd)
        assertEquals(200, sleep.parentPid)
        assertEquals(emptyList<Int>(), proc.mapsRead)
    }

    /** `cd /sdcard && nautilus .`: only the mapped files name the distro. */
    @Test
    fun cwdInAnAndroidBind() {
        val proc = FakeProc(
            mapOf(
                200 to Proc("/storage/emulated/0/Download", "nautilus .", maps = nautilusMaps),
                // TAWC's own helper, no guest.
                201 to Proc("/", "Xwayland :0", exe = "/data/app/x/lib/arm64/libxwayland.so", maps = TAWCROOT_MAP),
            ),
        )
        val p = scan(proc, "test").single()
        assertEquals(200, p.pid)
        assertEquals("test", p.ownerInstallId)
        assertEquals("nautilus .", p.guestCommand)
        assertEquals("/storage/emulated/0/Download", p.cwd)
        assertEquals(setOf("test"), busy(proc, "test"))
        // Another distro's, or none of the known ones.
        assertEquals(emptySet<String>(), busy(proc, "other"))
        assertEquals("test", scan(proc, "other").single().orphanRootfsId)
    }

    /** Between exec and the program's start the command line is tawcroot's. */
    @Test
    fun execChildIsNamedByItsFiles() {
        val child = "$TAWCROOT --exec-child 5"
        val proc = FakeProc(
            mapOf(
                200 to Proc("$DISTROS/test/rootfs/root", child, maps = nautilusMaps),
                201 to Proc("$DISTROS/test/rootfs/root", child, maps = TAWCROOT_MAP),
            ),
        )
        val (mapped, notYet) = scan(proc, "test")
        assertEquals("/usr/bin/nautilus", mapped.guestCommand)
        assertEquals("nautilus", mapped.displayCommand)
        assertEquals("root", notYet.displayCommand)
    }

    @Test
    fun wrapperShowsWhatItRuns() {
        val proc = FakeProc(
            mapOf(
                200 to Proc(
                    "$DISTROS/test/rootfs/root",
                    "$TAWCROOT -s -r $DISTROS/test/rootfs -- /usr/bin/env -i HOME=/root A=b /bin/bash -lc zen",
                ),
            ),
        )
        assertEquals("zen", scan(proc, "test").single().guestCommand)
    }

    @Test
    fun busyStopsAtTheFirstProgram() {
        val proc = FakeProc(
            mapOf(
                // The session bus, a file helper it started, and one that detached.
                200 to Proc("$DISTROS/test/rootfs/root", "dbus-daemon --nofork"),
                201 to Proc("$DISTROS/test/rootfs", "/usr/libexec/xdg-desktop-portal-gtk", parent = 200),
                202 to Proc("$DISTROS/test/rootfs", "/usr/libexec/gvfsd", parent = 1),
                210 to Proc("$DISTROS/other/rootfs/root", "zen"),
                220 to Proc("$DISTROS/test/rootfs/root", "zen"),
                221 to Proc("$DISTROS/test/rootfs/root", "zen -contentproc", parent = 220),
                222 to Proc("/", "zen -contentproc", parent = 220),
            ),
        )
        GuestServices.add(200)
        assertEquals(setOf("test"), busy(proc, "test"))
        assertFalse(221 in proc.pidsAsked)
        assertEquals(emptyList<Int>(), proc.mapsRead)
        assertEquals(setOf("test", "other"), busy(proc, "test", "other"))
        assertEquals(emptySet<String>(), busy(proc))
        // The services alone don't count.
        val idle = FakeProc(proc.procs.filterKeys { it < 210 })
        assertEquals(emptySet<String>(), busy(idle, "test"))
        assertEquals(emptyList<ProcessInfo>(), GuestServices.withoutServices(scan(idle, "test")))
    }

    /**
     * A running distro: TAWC's services with what they started, helpers
     * that detached, a zombie, and (from 300 on) programs. The command
     * lines were recorded on a tablet, links and parents are made up.
     */
    private fun distro(id: String, base: Int): Map<Int, Proc> {
        val root = "$DISTROS/$id/rootfs"
        val dbus = "dbus-daemon --config-file=/usr/share/tawc/dbus/session.conf --nofork --nopidfile"
        val zen = "/opt/zen/zen -contentproc -ipcHandle 0 -signalPipe 1 -initialChannelId"
        return mapOf(
            10 to Proc("$root/root", dbus, comm = "dbus-daemon"),
            11 to Proc("$root/root", "/usr/libexec/xdg-desktop-portal", parent = base + 10),
            12 to Proc("$root/", "/usr/libexec/gvfsd-fuse /run/gvfs -f", parent = base + 11),
            20 to Proc(root, "/bin/sh /usr/share/tawc/audio/tawc-audio.sh", comm = "sh"),
            21 to Proc(root, "pipewire", parent = base + 20),
            22 to Proc(root, "wireplumber", parent = base + 20),
            23 to Proc("/storage/emulated/0", "pipewire-pulse", parent = base + 20, maps = nautilusMaps.replace("/test/", "/$id/")),
            30 to Proc("$root/root", "/usr/bin/syncthing serve --no-browser"),
            31 to Proc("$root/root", "/usr/bin/syncthing serve --no-browser", parent = base + 30),
            40 to Proc(root, "/usr/libexec/gvfsd", parent = 1),
            41 to Proc(root, "/usr/libexec/gvfsd-metadata", parent = 1),
            42 to Proc(root, "/usr/libexec/dconf-service", parent = 1),
            43 to Proc(root, "gpg-agent --homedir /etc/pacman.d/gnupg --use-standard-socket --daemon", parent = 1),
            50 to Proc(null, "", exe = null, comm = "zen"),
            51 to Proc("/", "/data/app/x/lib/arm64/libxwayland.so :0", exe = "/data/app/x/lib/arm64/libxwayland.so", maps = TAWCROOT_MAP),
            300 to Proc("$root/root", "/bin/bash -l", comm = "bash"),
            301 to Proc("$root/root", "/usr/local/bin/zen", parent = base + 300),
            302 to Proc("/", zen, parent = base + 301, maps = nautilusMaps.replace("/test/", "/$id/")),
            // What only its files tell: started in /sdcard.
            303 to Proc("/storage/emulated/0/Download", "nautilus .", maps = nautilusMaps.replace("/test/", "/$id/")),
        ).mapKeys { it.key + base }
    }

    private fun addServices(base: Int) = listOf(10, 20, 30).forEach { GuestServices.add(base + it) }

    @Test
    fun sameAnswersAsBefore() {
        addServices(1000)
        addServices(2000)
        val app = mapOf(OWN to Proc("/", "me.phie.tawc", parent = ZYGOTE))
        fun check(procs: Map<Int, Proc>, expected: Set<String>) {
            val proc = FakeProc(app + procs)
            for (known in listOf(arrayOf("test"), arrayOf("other"), arrayOf("test", "other"))) {
                assertEquals(ProcfsScanner149(proc).scan(pairs(known), slots(known), OWN), scan(proc, *known))
                assertEquals(expected intersect known.toSet(), busy149(proc, *known))
                assertEquals(expected intersect known.toSet(), busy(proc, *known))
            }
        }
        val test = distro("test", 1000)
        val other = distro("other", 2000)
        val testServices = test.filterKeys { it < 1300 }
        val otherServices = other.filterKeys { it < 2300 }
        check(testServices + otherServices, emptySet())
        check(test + otherServices, setOf("test"))
        check(testServices + other, setOf("other"))
        check(test + other, setOf("test", "other"))
        // Each program alone, the one in /sdcard too.
        for (pid in 1300..1303) check(testServices + otherServices + (pid to test.getValue(pid)), setOf("test"))
    }

    /** The distro lock opens for a running program: never for more than before. */
    @Test
    fun neverMoreThanBefore() {
        val random = Random(1)
        val commands = (distro("test", 0).values.map { it.cmdline } + "$TAWCROOT --exec-child 5").distinct()
        val folders = listOf(
            "$DISTROS/test/rootfs", "$DISTROS/test/rootfs/root", "$DISTROS/other/rootfs", "$DISTROS/gone/rootfs (deleted)",
            "$DISTROS/test", "/", "/storage/emulated/0", null,
        )
        val maps = listOf(
            "", TAWCROOT_MAP, nautilusMaps, nautilusMaps.replace("/test/", "/other/"),
            // Files of two distros: the program decides.
            nautilusMaps.replace("/test/rootfs/usr/lib", "/other/rootfs/usr/lib"),
        )
        val files = listOf("cwd", "exe", "stat", "cmdline", "comm", "maps")
        var named = 0
        repeat(600) {
            GuestServices.resetForTest()
            val pids = (200..212).filter { random.nextInt(3) > 0 }
            val procs = pids.associateWith { pid ->
                Proc(
                    folders.random(random), commands.random(random), comm = "c",
                    parent = (pids.filter { it < pid } + listOf(1, OWN, 199)).random(random),
                    exe = listOf(TAWCROOT, TAWCROOT, "$DISTROS/test/rootfs/usr/bin/x", null).random(random),
                    maps = maps.random(random),
                )
            } + (OWN to Proc("/", "me.phie.tawc", parent = ZYGOTE))
            pids.filter { random.nextInt(5) == 0 }.forEach(GuestServices::add)
            val broken = pids.flatMap { pid -> files.map { "$pid/$it" } }.filter { random.nextInt(20) == 0 }.toSet()
            for (proc in listOf(FakeProc(procs), FakeProc(procs, broken))) {
                for (known in listOf(arrayOf("test"), arrayOf("other"), arrayOf("test", "other"))) {
                    assertEquals(ProcfsScanner149(proc).scan(pairs(known), slots(known), OWN), scan(proc, *known))
                    val before = busy149(proc, *known)
                    val now = busy(proc, *known)
                    assertTrue("$now, before $before", before.containsAll(now))
                    named += now.size
                }
            }
        }
        assertTrue(named > 100)
    }

    /** A process that can't be read, or ended meanwhile, runs nothing. */
    @Test
    fun unclearDoesNotCount() {
        val procs = mapOf(200 to Proc("$DISTROS/test/rootfs/root", "bash"))
        assertEquals(setOf("test"), busy(FakeProc(procs), "test"))
        for (file in listOf("200/stat", "200/cmdline")) {
            assertEquals(file, emptySet<String>(), busy(FakeProc(procs, setOf(file)), "test"))
        }
        // No owner to be read: neither.
        assertEquals(emptySet<String>(), busy(FakeProc(procs, setOf("200/cwd")), "test"))
    }

    /** What a service started, just as the process between them ends. */
    @Test
    fun parentThatEndsDuringTheScan() {
        GuestServices.add(200)
        val proc = object : FakeProc(
            mapOf(
                200 to Proc("$DISTROS/test/rootfs", "dbus-daemon"),
                202 to Proc("$DISTROS/test/rootfs", "/usr/bin/helper", parent = 201),
            ),
        ) {
            var asked = 0
            override fun small(pid: Int, name: String): String? {
                val text = super.small(pid, name)
                // For the walk, for the chain, then: 201 is gone.
                return if (pid == 202 && name == "stat" && ++asked > 2) text?.replace(" 201 ", " 1 ") else text
            }
        }
        assertEquals(emptySet<String>(), busy(proc, "test"))
    }

    @Test
    fun installScopeAndCmdlineMatch() {
        val proc = FakeProc(
            mapOf(
                200 to Proc("/", "tar -C $DISTROS/test/rootfs -x"),
                201 to Proc("$DISTROS/test/rootfs/root", "bash"),
                202 to Proc("$DISTROS/other/rootfs/root", "bash"),
            ),
        )
        val procs = AppUidProcfsScanner.scan(
            listOf("$DISTROS/test/rootfs" to "test"), null, OWN, "$DISTROS/test", "test", proc,
        )
        assertEquals(listOf(200, 201), procs.map { it.pid })
        assertTrue(procs.all { it.ownerInstallId == "test" })
    }

    @Test
    fun executableMappingsOfARecordedProcess() {
        val expected = nautilusMaps.lines().filter { it.split(Regex(" +")).getOrNull(1)?.contains('x') == true }
            .mapNotNull { line -> line.indexOf('/').takeIf { it > 0 && '[' !in line }?.let { line.substring(it) } }
        assertEquals("$DISTROS/test/rootfs/usr/bin/nautilus", expected.last { it.endsWith("nautilus") })
        assertEquals(expected, mappings(nautilusMaps.byteInputStream()))
        // Read a few bytes at a time, and a line longer than the buffer.
        assertEquals(expected, mappings(Trickle(nautilusMaps.toByteArray(), 7)))
        val long = "/" + "a b/".repeat(10_000) + "x"
        assertEquals(listOf(long), mappings("1-2 r-xp 0 00:00 7   $long\n3-4 r--p 0 00:00 7 /no".byteInputStream()))
        // No newline at the end; not executable; no file.
        assertEquals(listOf("/a (deleted)"), mappings("1-2 r-xp 0 00:00 7 /a (deleted)".byteInputStream()))
        assertEquals(emptyList<String>(), mappings("1-2 rw-p 0 0:0 7 /x\n1-2 r-xp 0 0:0 0 \n1-2 r-xp 0 0:0 0 [anon:/x]\n\n1".byteInputStream()))
    }

    private fun mappings(maps: InputStream): List<String> {
        val out = ArrayList<String>()
        executableMappings(maps) { out += it; false }
        return out
    }

    private class Trickle(bytes: ByteArray, val step: Int) : ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, step))
    }

    private companion object {
        const val OWN = 100
        /** The app's parent, which it may not see. */
        const val ZYGOTE = 50
        const val DISTROS = "/data/data/me.phie.tawc/distros"
        const val TAWCROOT = "/data/app/x/lib/arm64/libtawcroot.so"
        const val TAWCROOT_MAP = "2000004000-2000027000 r-xp 00000000 fd:30 322141    $TAWCROOT\n"
    }
}
