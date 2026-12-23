package me.phie.tawc.battery

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatterySettingsTest {
    @Test
    fun defaults() {
        val r = BatteryRules.of(null, null)
        assertEquals(PowerMode.NORMAL, r.foreground)
        assertEquals(PowerMode.PAUSE, r.background)
        assertEquals(30, r.afterMinutes)
        assertEquals(PowerMode.CLOSE, r.after)
        assertEquals(false, r.forceClose)
        assertEquals(false, r.onlyOnBattery)
    }

    @Test
    fun `an app's choice beats the distro's, field by field`() {
        val app = BatterySettings(background = PowerMode.NORMAL, forceClose = false)
        val distro = BatterySettings(background = PowerMode.THROTTLED, afterMinutes = 5, forceClose = true)
        val r = BatteryRules.of(app, distro)
        assertEquals(PowerMode.NORMAL, r.background)
        assertEquals(5, r.afterMinutes)
        assertEquals(false, r.forceClose)
    }

    @Test
    fun `after is never lighter than the background mode`() {
        for (background in BatterySettings.BACKGROUND_MODES) for (after in PowerMode.entries) {
            val r = BatteryRules.of(BatterySettings(background = background, after = after))
            assertEquals(maxOf(background, after), r.after)
        }
    }

    @Test
    fun `json round trip, and bad values fall back`() {
        val s = BatterySettings(PowerMode.THROTTLED, PowerMode.PAUSE, 45, PowerMode.NORMAL, true, false)
        assertEquals(s, BatterySettings.fromJson(JSONObject(s.toJson().toString())))
        assertNull(BatterySettings.fromJson(null))
        assertNull(BatterySettings.fromJson(JSONObject("""{"foreground":"pause","background":"close","afterMinutes":0,"after":7}""")))
    }

    @Test
    fun `an app with windows of two entries gets the lightest of both`() {
        val r = BatteryRules.lightest(
            listOf(BatteryRules.of(null), BatteryRules.of(BatterySettings(background = PowerMode.NORMAL, after = PowerMode.NORMAL))),
        )
        assertEquals(PowerMode.NORMAL, r.background)
        assertEquals(PowerMode.NORMAL, r.after)
    }
}
