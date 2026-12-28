package me.phie.tawc.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The sync folder's file format, and the distro's own files. */
class SyncItemTest {
    @Test
    fun equalContentIsEqualText() {
        val a = JSONObject("""{"b":1.0,"a":{"y":[1,2],"x":"ü\n"},"c":true,"n":null}""")
        val b = JSONObject("""{"n":null,"a":{"x":"ü\n","y":[1,2]},"c":true,"b":1}""")
        assertEquals(Json.canonical(a), Json.canonical(b))
        assertNotEquals(Json.canonical(a), Json.canonical(JSONObject("""{"b":1.5}""")))
        assertEquals(Json.canonical(a), Json.canonical(Json.parse(Json.canonical(a))))
    }

    @Test
    fun filesRoundTripAndKeepUnknownItems() {
        val f = DeviceFile(
            "abcdef", "Tab", "arch",
            mapOf("app:vlc" to SyncItem(5, "abcdef", "{}"), "later:x" to SyncItem(6, "ghijkl", """{"z":[1]}"""), "tile:q" to SyncItem(7, "abcdef", null)),
        )
        assertEquals(f, DeviceFile.parse(f.toJson()))
        assertEquals(f.toJson(), DeviceFile.parse(f.toJson())!!.toJson())
    }

    @Test
    fun otherFilesAreNoDeviceFiles() {
        for (t in listOf("", "{", "[]", "hello", "{}", """{"format":1}""", """{"format":1,"device":"a"}""")) assertNull(DeviceFile.parse(t))
        val whole = DeviceFile("abcdef", "Tab", "arch", mapOf("app:vlc" to SyncItem(5, "abcdef", "{}"))).toJson()
        for (n in 1 until whole.length - 2) assertNull(DeviceFile.parse(whole.take(n)))
        try {
            DeviceFile.parse("""{"format":2,"device":"abcdef"}""")
            fail()
        } catch (_: DeviceFile.TooNew) {
        }
    }

    @Test
    fun theNewestVersionOfEachItemCounts() {
        val a = DeviceFile("a", "", "", mapOf("x" to SyncItem(5, "a", "{}"), "y" to SyncItem(5, "a", "{}")))
        val b = DeviceFile("b", "", "", mapOf("x" to SyncItem(5, "b", null), "y" to SyncItem(4, "b", null)))
        val m = DeviceFile.merge(listOf(a, b))
        assertEquals(m, DeviceFile.merge(listOf(b, a)))
        assertTrue(m.getValue("x").deleted)
        assertEquals("a", m.getValue("y").by)
    }

    @Test
    fun configAndStateRoundTrip() {
        val c = SyncConfig.new("Work").copy(on = true, folder = GuestFolder("personal", "/root/Sync"), askInstalls = true)
        assertEquals(c, SyncConfig.fromJson(c.toJson()))
        assertNull(SyncConfig.fromJson("{}"))
        val s = SyncState(
            "p", mapOf("app:vlc" to SyncItem(5, "abcdef", "{}")),
            mapOf(
                "app:vlc" to Applied(SyncItem.Version(5, "abcdef"), "1", outcome = Applied.Outcome.FAILED, tries = 2),
                "tile:x" to Applied(null, "h", "tawc:app:x", "i", "j"),
            ),
            mapOf("history.log" to "12 ab"), mapOf("package:arch:x" to listOf("y")), ask = true,
        )
        assertEquals(s, SyncState.fromJson(s.toJson()))
    }

    @Test
    fun shareNames() {
        assertEquals("Personal", SyncConfig.cleanShare(" Personal "))
        assertEquals("a b", SyncConfig.cleanShare("a/b"))
        assertEquals("x", SyncConfig.cleanShare("../x"))
        assertNull(SyncConfig.cleanShare("..."))
        assertNull(SyncConfig.cleanShare(" / "))
    }
}
