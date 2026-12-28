package me.phie.tawc.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** [AppSync] between devices that share a folder. */
class AppSyncTest {
    private var clock = 1_000L

    private inner class Device(val name: String, val folder: HashMap<String, Map<String, SyncItem>>, val distro: String = "debian-sid") {
        val here = HashMap<String, String>()
        /** What the user removed since the last look. */
        val removed = HashSet<String>()
        var items = emptyMap<String, SyncItem>()
        var applied = emptyMap<String, Applied>()
        var joined = false
        var last: AppSync.Result? = null

        fun install(key: String, data: String = "{}") { here[key] = data }
        fun remove(key: String) { here -= key; removed += key }

        fun look(): AppSync.Result {
            clock += 10
            val remote = DeviceFile.merge(folder.map { (d, i) -> DeviceFile(d, d, "", i) })
            val r = AppSync(name, clock, !joined, distro).merge(here, { it in removed }, items, applied, remote)
            joined = true
            removed.clear()
            // The engine passes on what this distro has no use for.
            items = remote.filterKeys { !SyncKey.isInstallable(it, distro) } + r.items
            applied = r.applied
            folder[name] = items
            last = r
            return r
        }

        /** Does what is to be done, and looks again. */
        fun sync(): AppSync.Result {
            for (j in look().jobs) if (j.install) here[j.key] = j.item.data!! else here -= j.key
            return look()
        }
    }

    private val vlc = "app:vlc"
    private val htop = "package:debian-sid:htop"

    @Test
    fun installsAndUninstallsReachTheOtherDevice() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        val b = Device("b", f)
        a.sync(); b.sync()
        a.install(vlc); a.install(htop)
        a.sync()
        assertEquals(listOf(vlc, htop).sorted(), b.look().jobs.map { it.key }.sorted())
        b.sync()
        assertEquals(a.here, b.here)
        assertTrue(b.last!!.sent.isEmpty() && b.last!!.jobs.isEmpty())
        b.remove(vlc)
        b.sync()
        a.sync()
        assertEquals(setOf(htop), a.here.keys)
        a.install(vlc)
        a.sync(); b.sync()
        assertEquals(setOf(vlc, htop), b.here.keys)
    }

    @Test
    fun whatAnUpgradeDroppedStaysElsewhereAndIsNotPutBack() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        val b = Device("b", f)
        a.install(htop)
        a.sync(); b.sync()
        b.here -= htop
        assertTrue(b.sync().jobs.isEmpty())
        a.sync()
        assertEquals(setOf(htop), a.here.keys)
        assertTrue(b.here.isEmpty())
        // Back by hand: the same one again, no news for the others.
        b.install(htop)
        assertTrue(b.sync().sent.isEmpty())
        b.remove(htop)
        b.sync(); a.sync()
        assertTrue(a.here.isEmpty())
    }

    @Test
    fun theFirstSyncOnlyAdds() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        a.install(vlc); a.install(htop)
        a.sync()
        a.remove(htop)
        a.sync()
        val b = Device("b", f)
        b.install(htop)
        val jobs = b.look().jobs
        assertEquals(listOf(vlc), jobs.map { it.key })
        b.sync(); a.sync()
        assertEquals(setOf(vlc, htop), a.here.keys)
        assertEquals(setOf(vlc, htop), b.here.keys)
    }

    @Test
    fun otherKindsOfDistroShareAppsOnly() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        val b = Device("b", f, "arch")
        a.install(vlc); a.install(htop); a.install("repo:debian-sid:x.list", """{"text":"1"}""")
        a.sync(); b.sync()
        assertEquals(setOf(vlc), b.here.keys)
        // Passed on all the same.
        val c = Device("c", HashMap(mapOf("b" to b.items)))
        c.sync()
        assertEquals(a.here, c.here)
    }

    @Test
    fun repositoriesChange() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        val b = Device("b", f)
        val repo = "repo:debian-sid:x.list"
        a.install(repo, """{"text":"1"}""")
        a.sync()
        b.install(repo, """{"text":"0"}""")
        // Both have it: the one that is synced already counts.
        b.sync(); a.sync()
        assertEquals("""{"text":"1"}""", b.here[repo])
        assertEquals("""{"text":"1"}""", a.here[repo])
        b.install(repo, """{"text":"2"}""")
        b.sync(); a.sync()
        assertEquals("""{"text":"2"}""", a.here[repo])
        a.remove(repo)
        a.sync(); b.sync()
        assertTrue(b.here.isEmpty())
    }

    @Test
    fun aJobStaysUntilItIsDone() {
        val f = HashMap<String, Map<String, SyncItem>>()
        val a = Device("a", f)
        val b = Device("b", f)
        a.install(vlc)
        a.sync()
        repeat(3) { assertEquals(listOf(vlc), b.look().jobs.map { it.key }) }
        // Given up here: no job without a reason to try again.
        val item = b.items.getValue(vlc)
        b.applied = b.applied + (vlc to Applied(version = item.version, outcome = Applied.Outcome.SKIPPED))
        val j = b.look().jobs.single()
        assertEquals(Applied.Outcome.SKIPPED, j.before?.outcome)
        // Removed and installed again elsewhere: a new one.
        a.remove(vlc); a.sync(); b.look()
        a.install(vlc); a.sync()
        assertEquals(null, b.look().jobs.single().before?.outcome)
        // An uninstall that waits isn't taken for an install.
        b.sync()
        a.remove(vlc); a.sync()
        repeat(3) { assertEquals(false, b.look().jobs.single().install) }
        assertTrue(b.last!!.sent.isEmpty())
    }

    @Test
    fun devicesAgreeInTheEnd() {
        for (seed in 1..300) {
            val r = Random(seed)
            val f = HashMap<String, Map<String, SyncItem>>()
            val devices = listOf("a", "b", "c").map { Device(it, f) }
            repeat(40) {
                val d = devices[r.nextInt(3)]
                val key = listOf(vlc, htop, "app:zen", "package:debian-sid:gimp")[r.nextInt(4)]
                when (r.nextInt(5)) {
                    0 -> d.install(key)
                    1 -> if (key in d.here) d.remove(key)
                    2 -> d.look()
                    else -> d.sync()
                }
            }
            repeat(3) { devices.forEach { it.sync() } }
            for (d in devices) {
                assertEquals("seed $seed", devices[0].here, d.here)
                assertTrue("seed $seed", d.look().jobs.isEmpty() && d.last!!.sent.isEmpty())
            }
        }
    }
}
