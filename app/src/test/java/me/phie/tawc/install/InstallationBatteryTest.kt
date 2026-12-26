package me.phie.tawc.install

import me.phie.tawc.battery.BatteryRules
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.PowerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InstallationBatteryTest {
    private fun old(battery: String) =
        Installation.fromJson("""{"id": "arch", "arch": "arm64-v8a", "battery": $battery}""")

    @Test
    fun `the old default saved as a choice follows the new one`() {
        assertNull(old("""{"afterMinutes": 30}""").battery)
        val r = old("""{"afterMinutes": 30, "background": "throttled"}""")
        assertEquals(BatterySettings(background = PowerMode.THROTTLED), r.battery)
        assertEquals(60, BatteryRules.of(r.battery).afterMinutes)
        assertEquals(r, Installation.fromJson(r.toJson()))
    }

    @Test
    fun `other old times stay`() {
        assertEquals(45, old("""{"afterMinutes": 45}""").battery?.afterMinutes)
    }

    @Test
    fun `thirty minutes picked now stay`() {
        val picked = old("{}").copy(battery = BatterySettings(afterMinutes = 30))
        assertEquals(30, Installation.fromJson(picked.toJson()).battery?.afterMinutes)
    }
}
