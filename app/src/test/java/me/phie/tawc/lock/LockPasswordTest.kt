package me.phie.tawc.lock

import me.phie.tawc.sync.SyncItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LockPasswordTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun password(name: String) = LockPassword(File(tmp.root, name), rounds = 1000)

    @Test
    fun onlyTheRightOneOpens() {
        val p = password("a")
        assertFalse(p.isSet || p.matches("") || p.matches("1234"))
        p.set("1234", usedHere = true)
        assertTrue(p.isSet && p.usedHere && p.matches("1234"))
        assertFalse(p.matches("12345") || p.matches("") || p.matches("1234 "))
        assertFalse("1234\"" in File(tmp.root, "a").readText())
        p.set("new one", usedHere = false)
        assertTrue(p.matches("new one"))
        assertFalse(p.matches("1234") || p.usedHere)
    }

    @Test
    fun aScreenLockSetUpLaterIsRemembered() {
        val p = password("a")
        p.setUsedHere(true)
        assertFalse(p.isSet || p.usedHere)
        p.set("1234", usedHere = false)
        p.setUsedHere(true)
        assertTrue(p.usedHere && p.matches("1234"))
        p.setUsedHere(false)
        assertFalse(p.usedHere)
    }

    @Test
    fun theNewestCounts() {
        val a = password("a")
        val b = password("b")
        assertNull(b.newest(null) { true })
        a.set("first", usedHere = false, now = 1000)
        assertTrue(b.newest(a.newest(null) { true }) { true }!!.time == 1000L && b.usedHere && !a.usedHere)
        b.set("second", usedHere = true, now = 500)
        // Set later, whatever the clock says.
        assertTrue(a.newest(b.newest(null) { true }) { false }!!.time > 1000)
        assertTrue(a.matches("second"))
        assertFalse(a.usedHere)
        val now = b.newest(null) { true }!!
        for (bad in listOf(null, "{}", "{\"hash\":\"\",\"salt\":\"\",\"rounds\":1000}", now.data!!.replace("1000", "1"))) {
            assertEquals(now, b.newest(SyncItem(now.time + 1000, "x", bad)) { true })
        }
        assertTrue(b.matches("second"))
    }

    @Test
    fun aBrokenFileIsNoPassword() {
        File(tmp.root, "a").writeText("{\"t\": 1")
        assertFalse(password("a").isSet || password("a").matches(""))
    }

    @Test
    fun wrongTriesCostTime() {
        val t = LockTries()
        repeat(4) { t.tried(false, 0) }
        assertEquals(0, t.wait(0))
        t.tried(false, 1000)
        assertEquals(30_000, t.wait(1000))
        assertEquals(1, t.wait(30_999))
        assertEquals(0, t.wait(31_000))
        t.tried(false, 40_000)
        assertEquals(30_000, t.wait(40_000))
        t.tried(true, 80_000)
        t.tried(false, 80_000)
        assertEquals(0, t.wait(80_000))
    }
}
