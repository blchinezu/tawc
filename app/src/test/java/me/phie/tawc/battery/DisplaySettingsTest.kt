package me.phie.tawc.battery

import me.phie.tawc.DeskFullscreen
import me.phie.tawc.GuiScale.AUTOMATIC
import me.phie.tawc.GuiScale.OFF
import me.phie.tawc.Screen
import me.phie.tawc.launcher.EntryFields
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplaySettingsTest {
    @Test
    fun roundTrip() {
        val all = DisplaySettings(resolution = 70, guiScale = 1.25f, externalGuiScale = 1f, deskGuiScale = 1.5f, minRate = 30, blurRecents = false, textScale = 1.3f, deskFullscreen = DeskFullscreen.BARS)
        assertEquals(all, DisplaySettings.fromJson(JSONObject(all.toJson().toString())))
        val automatic = DisplaySettings(guiScale = AUTOMATIC, externalGuiScale = AUTOMATIC, deskGuiScale = AUTOMATIC)
        assertEquals(automatic, DisplaySettings.fromJson(JSONObject(automatic.toJson().toString())))
        val off = DisplaySettings(deskGuiScale = OFF)
        assertEquals(off, DisplaySettings.fromJson(JSONObject(off.toJson().toString())))
        // Each word only where it means something.
        assertNull(DisplaySettings.fromJson(JSONObject("""{"guiScale":"off","externalGuiScale":"off","deskFullscreen":"auto"}""")))
    }

    @Test
    fun badValuesFallBackToTheDefault() {
        assertNull(DisplaySettings.fromJson(null))
        assertNull(DisplaySettings.fromJson(JSONObject("""{"resolution":10,"guiScale":"big","externalGuiScale":0,"minRate":0,"blurRecents":"yes"}""")))
        assertEquals(
            DisplaySettings(resolution = 100),
            DisplaySettings.fromJson(JSONObject("""{"resolution":100,"guiScale":99}""")),
        )
    }

    @Test
    fun anAppComesBeforeItsDistro() {
        val distro = DisplaySettings(resolution = 50, guiScale = 3f)
        assertEquals(WindowScale.DEFAULT, WindowScale.of(null, null))
        assertEquals(WindowScale(gui = 3f, resolution = 0.5f), WindowScale.of(null, distro))
        assertEquals(WindowScale(gui = 3f, resolution = 1f), WindowScale.of(DisplaySettings(resolution = 100), distro))
        assertEquals(WindowScale(gui = 1.5f, resolution = 0.5f), WindowScale.of(DisplaySettings(guiScale = 1.5f), distro))
        assertEquals(1.3f, WindowScale.of(null, DisplaySettings(textScale = 1.3f)).text)
        assertNull(WindowScale.DEFAULT.text)
        // Automatic is a choice, too.
        assertEquals(AUTOMATIC, WindowScale.of(DisplaySettings(guiScale = AUTOMATIC), distro).gui)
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
    fun eachKindOfDisplayHasItsOwnScale() {
        val main = Screen(external = false, automatic = 1.75f)
        val monitor = Screen(external = true, automatic = 1f)
        val nothing = WindowScale.DEFAULT
        assertEquals(1.75f, nothing.guiOn(main, appWide = null))
        assertEquals(1f, nothing.guiOn(monitor, appWide = null))
        assertEquals(2.5f, nothing.guiOn(main, appWide = 2.5f))
        assertEquals(1.25f, nothing.guiOn(monitor, appWide = 1.25f))

        // One chosen for the main screen stays there.
        val zen = WindowScale(gui = 2f, resolution = 0.5f)
        assertEquals(2f, zen.guiOn(main, appWide = 2.5f))
        assertEquals(1f, zen.guiOn(monitor, appWide = null))
        assertEquals(1.5f, WindowScale(externalGui = 1.5f).guiOn(monitor, appWide = 1.25f))
        assertEquals(0.5f, zen.resolutionOn(main))
        assertEquals(1f, zen.resolutionOn(monitor))

        // Automatic below a scale chosen in Settings.
        assertEquals(1.75f, WindowScale(gui = AUTOMATIC).guiOn(main, appWide = 2.5f))
        assertEquals(1f, WindowScale(externalGui = AUTOMATIC).guiOn(monitor, appWide = 1.25f))
    }

    @Test
    fun aKeyboardAndMouseHaveAScaleOfTheirOwn() {
        val touch = Screen(external = false, automatic = 1.75f)
        val desk = touch.copy(desk = true)
        val nothing = WindowScale.DEFAULT
        // By default one step smaller than what the window has without them.
        assertEquals(1.5f, nothing.guiOn(desk, null, null))
        assertEquals(1.75f, WindowScale(gui = 2f).guiOn(desk, null, null))
        assertEquals(2.25f, nothing.guiOn(desk, 2.5f, null))
        assertEquals(1.75f, nothing.guiOn(desk, null, OFF))
        // The app's, its browser's, the distro's, the one in Settings.
        assertEquals(1.25f, nothing.guiOn(desk, null, 1.25f))
        assertEquals(1.25f, WindowScale(gui = 2f).guiOn(desk, null, 1.25f))
        val distro = DisplaySettings(guiScale = 2f, deskGuiScale = 1.5f)
        assertEquals(1.5f, WindowScale.of(null, null, distro).guiOn(desk, null, 1.25f))
        assertEquals(1f, WindowScale.of(null, DisplaySettings(deskGuiScale = 1f), distro).guiOn(desk, null, 1.25f))
        // Off again below one that is on: as without them.
        val off = WindowScale.of(DisplaySettings(deskGuiScale = OFF), null, distro)
        assertEquals(2f, off.guiOn(desk, null, 1.25f))
        assertEquals(1.75f, WindowScale(deskGui = OFF).guiOn(desk, null, 1.25f))
        assertEquals(2.5f, WindowScale(deskGui = OFF).guiOn(desk, 2.5f, 1.25f))
        // Without them, and on a monitor, it doesn't matter.
        assertEquals(2f, WindowScale.of(null, distro).guiOn(touch, null, 1.25f))
        assertEquals(1f, WindowScale.of(null, distro).guiOn(Screen(external = true, automatic = 1f), null, 1.25f))

        // The compositor has the app-wide one, not that it is off here.
        assertEquals(0f, nothing.ownGuiOn(desk, null, 1.25f))
        assertEquals(0f, nothing.ownGuiOn(desk, null, null))
        assertEquals(1.5f, WindowScale(deskGui = AUTOMATIC).ownGuiOn(desk, null, OFF))
        assertEquals(1.75f, WindowScale(deskGui = OFF).ownGuiOn(desk, null, 1.25f))
        assertEquals(0f, WindowScale(deskGui = OFF).ownGuiOn(touch, null, 1.25f))
        assertEquals(1.5f, WindowScale(deskGui = 1.5f).ownGuiOn(desk, null, null))
        assertEquals(1.25f, WindowScale(gui = 2f).ownGuiOn(desk, null, 1.25f))
    }

    @Test
    fun aKeyboardAndMouseFillTheMainScreen() {
        val touch = Screen(external = false, automatic = 1.75f)
        val desk = touch.copy(desk = true)
        val distro = DisplaySettings(deskFullscreen = DeskFullscreen.BARS)
        val here = WindowScale.of(null, null, distro)
        assertEquals(DeskFullscreen.BARS, here.deskFullscreenOn(desk, fills = true))
        assertEquals(DeskFullscreen.OFF, WindowScale.of(DisplaySettings(deskFullscreen = DeskFullscreen.OFF), null, distro).deskFullscreenOn(desk, fills = true))
        // Not in half a screen, without them, or on a monitor.
        assertEquals(DeskFullscreen.OFF, here.deskFullscreenOn(desk, fills = false))
        assertEquals(DeskFullscreen.OFF, here.deskFullscreenOn(touch, fills = true))
        assertEquals(DeskFullscreen.OFF, here.deskFullscreenOn(Screen(external = true, automatic = 1f), fills = true))
        assertEquals(DeskFullscreen.APP, DeskFullscreen.DEFAULT)
    }

    @Test
    fun theCompositorHasOnlyTheMainScreensAppWideScale() {
        val main = Screen(external = false, automatic = 1.75f)
        val monitor = Screen(external = true, automatic = 1f)
        assertEquals(0f, WindowScale.DEFAULT.ownGuiOn(main, appWide = 3f))
        assertEquals(0f, WindowScale(externalGui = 1.5f).ownGuiOn(main, appWide = 3f))
        assertEquals(2f, WindowScale(gui = 2f).ownGuiOn(main, appWide = 3f))
        assertEquals(1.5f, WindowScale(externalGui = 1.5f).ownGuiOn(monitor, appWide = 3f))
        assertEquals(3f, WindowScale.DEFAULT.ownGuiOn(monitor, appWide = 3f))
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
