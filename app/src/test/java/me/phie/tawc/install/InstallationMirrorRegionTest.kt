package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [Installation.mirrorRegion]: older records have none (the built-in
 * mirrors), a pick round-trips, and an unset one is not written, so
 * untouched records keep their JSON shape.
 */
class InstallationMirrorRegionTest {
    private fun record(extra: String = ""): String = """{"id": "arch", "arch": "arm64-v8a"$extra}"""

    @Test
    fun olderRecordHasNoRegion() {
        assertNull(Installation.fromJson(record()).mirrorRegion)
    }

    @Test
    fun regionRoundTrips() {
        val picked = Installation.fromJson(record()).copy(mirrorRegion = "cn")
        assertEquals("cn", Installation.fromJson(picked.toJson()).mirrorRegion)
    }

    @Test
    fun unsetRegionIsNotWritten() {
        val cleared = Installation.fromJson(record()).copy(mirrorRegion = "cn").copy(mirrorRegion = null)
        assertFalse(cleared.toJson().contains("mirrorRegion"))
        assertNull(Installation.fromJson(cleared.toJson()).mirrorRegion)
    }

    @Test
    fun explicitNullParsesAsUnset() {
        assertNull(Installation.fromJson(record(""", "mirrorRegion": null""")).mirrorRegion)
    }
}
