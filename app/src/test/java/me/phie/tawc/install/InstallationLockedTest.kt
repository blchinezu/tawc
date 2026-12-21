package me.phie.tawc.install

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Installation.locked]: the distro lock's flag (notes/distro-lock.md). */
class InstallationLockedTest {
    @Test
    fun olderRecordsAreUnlocked() {
        val old = Installation.fromJson("""{"id": "arch", "arch": "arm64-v8a"}""")
        assertFalse(old.locked)
        assertFalse(old.toJson().contains("\"locked\""))
    }

    @Test
    fun roundTrips() {
        val old = Installation.fromJson("""{"id": "arch", "arch": "arm64-v8a"}""")
        assertTrue(Installation.fromJson(old.copy(locked = true).toJson()).locked)
    }
}
