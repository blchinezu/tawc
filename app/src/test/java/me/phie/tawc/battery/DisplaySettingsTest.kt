package me.phie.tawc.battery

import me.phie.tawc.launcher.EntryFields
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplaySettingsTest {
    @Test
    fun roundTrip() {
        val all = DisplaySettings(resolution = 70, guiScale = 1.25f)
        assertEquals(all, DisplaySettings.fromJson(JSONObject(all.toJson().toString())))
    }

    @Test
    fun badValuesFallBackToTheDefault() {
        assertNull(DisplaySettings.fromJson(null))
        assertNull(DisplaySettings.fromJson(JSONObject("""{"resolution":10,"guiScale":"big"}""")))
        assertEquals(
            DisplaySettings(resolution = 100),
            DisplaySettings.fromJson(JSONObject("""{"resolution":100,"guiScale":99}""")),
        )
    }

    @Test
    fun anAppComesBeforeItsDistro() {
        val distro = DisplaySettings(resolution = 50, guiScale = 3f)
        assertEquals(WindowScale(0f, 1f), WindowScale.of(null, null))
        assertEquals(WindowScale(3f, 0.5f), WindowScale.of(null, distro))
        assertEquals(WindowScale(3f, 1f), WindowScale.of(DisplaySettings(resolution = 100), distro))
        assertEquals(WindowScale(1.5f, 0.5f), WindowScale.of(DisplaySettings(guiScale = 1.5f), distro))
    }

    @Test
    fun anEntryKeepsBatteryAndDisplay() {
        val fields = EntryFields(
            battery = BatterySettings(background = PowerMode.THROTTLED, afterMinutes = 5),
            display = DisplaySettings(resolution = 80),
        )
        assertEquals(fields, EntryFields.fromJson(JSONObject(fields.toJson().toString())))
    }
}
