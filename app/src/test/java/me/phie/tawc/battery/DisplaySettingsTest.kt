package me.phie.tawc.battery

import me.phie.tawc.launcher.EntryFields
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplaySettingsTest {
    @Test
    fun roundTrip() {
        val all = DisplaySettings(resolution = 70, guiScale = 1.25f, minRate = 30, blurRecents = false)
        assertEquals(all, DisplaySettings.fromJson(JSONObject(all.toJson().toString())))
    }

    @Test
    fun badValuesFallBackToTheDefault() {
        assertNull(DisplaySettings.fromJson(null))
        assertNull(DisplaySettings.fromJson(JSONObject("""{"resolution":10,"guiScale":"big","minRate":0,"blurRecents":"yes"}""")))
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
        val fast = DisplaySettings(minRate = 60)
        assertEquals(60, WindowScale.of(null, fast).minRate)
        // The slowest of all is a choice, too.
        assertEquals(10, WindowScale.of(DisplaySettings(minRate = 10), fast).minRate)
        assertEquals(24, WindowScale.of(null, distro).minRate)
        assertEquals(10, WindowScale.of(null, DisplaySettings(minRate = 10)).minRate)
        val blur = DisplaySettings(blurRecents = true)
        assertEquals(false, WindowScale.of(null, distro).blurRecents)
        assertEquals(true, WindowScale.of(DisplaySettings(resolution = 80), blur).blurRecents)
        assertEquals(false, WindowScale.of(DisplaySettings(blurRecents = false), blur).blurRecents)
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
