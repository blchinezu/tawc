package me.phie.tawc.levels

import me.phie.tawc.DeskFullscreen
import me.phie.tawc.GuiScale
import me.phie.tawc.PointerEmulation
import me.phie.tawc.R
import me.phie.tawc.battery.BatteryRules
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.KeyboardButtonMode
import me.phie.tawc.launcher.StartFullscreen

/** The three pages about how programs run, the same at every level. */
enum class RunPage(val key: String) {
    DISPLAY("display"),
    INPUT("input"),
    POWER("power");

    companion object {
        fun of(key: String): RunPage = entries.firstOrNull { it.key == key } ?: DISPLAY
    }
}

/** What a tile starts, which decides the settings it has. */
enum class TileKind { PROGRAM, WEBSITE, TERMINAL }

/**
 * One setting that every level can have (notes/levels.md). [default] counts
 * where no level says anything.
 */
class RunSetting<T : Any>(
    val id: String,
    val page: RunPage,
    val section: Int,
    val title: Int,
    val default: T,
    /** The tiles that have it; all of TAWC and distros have all. */
    private val kinds: Set<TileKind>,
    val get: (Choices) -> T?,
    val with: (Choices, T?) -> Choices,
) {
    fun isFor(kind: TileKind?): Boolean = kind == null || kind in kinds

    companion object {
        private val ALL = TileKind.entries.toSet()
        private val WINDOWS = setOf(TileKind.PROGRAM, TileKind.WEBSITE)

        val SCALE = RunSetting(
            "scale", RunPage.DISPLAY, R.string.run_section_size, R.string.run_scale, GuiScale.AUTOMATIC, WINDOWS,
            { it.display.guiScale }, { c, v -> c.copy(display = c.display.copy(guiScale = v)) },
        )
        val SCALE_DESK = RunSetting(
            "scale-desk", RunPage.DISPLAY, R.string.run_section_size, R.string.run_scale, GuiScale.AUTOMATIC, WINDOWS,
            { it.display.deskGuiScale }, { c, v -> c.copy(display = c.display.copy(deskGuiScale = v)) },
        )
        val SCALE_MONITOR = RunSetting(
            "scale-monitor", RunPage.DISPLAY, R.string.run_section_size, R.string.run_scale, GuiScale.AUTOMATIC, WINDOWS,
            { it.display.externalGuiScale }, { c, v -> c.copy(display = c.display.copy(externalGuiScale = v)) },
        )
        val TEXT = RunSetting(
            "text", RunPage.DISPLAY, R.string.run_section_size, R.string.run_text, 1f, setOf(TileKind.TERMINAL),
            { it.display.textScale }, { c, v -> c.copy(display = c.display.copy(textScale = v)) },
        )
        val FULLSCREEN = RunSetting(
            "fullscreen", RunPage.DISPLAY, R.string.run_section_fullscreen, R.string.run_fullscreen, StartFullscreen.OFF, ALL,
            { it.run.fullscreen }, { c, v -> c.copy(run = c.run.copy(fullscreen = v)) },
        )
        val DESK_FULLSCREEN = RunSetting(
            "desk-fullscreen", RunPage.DISPLAY, R.string.run_section_fullscreen, R.string.run_desk_fullscreen, DeskFullscreen.DEFAULT, ALL,
            { it.display.deskFullscreen }, { c, v -> c.copy(display = c.display.copy(deskFullscreen = v)) },
        )
        val SCREEN_ON = RunSetting(
            "screen-on", RunPage.DISPLAY, R.string.run_section_screen, R.string.run_screen_on, false, ALL,
            { it.run.keepScreenOn }, { c, v -> c.copy(run = c.run.copy(keepScreenOn = v)) },
        )
        val RESOLUTION = RunSetting(
            "resolution", RunPage.DISPLAY, R.string.run_section_screen, R.string.run_resolution, 100, WINDOWS,
            { it.display.resolution }, { c, v -> c.copy(display = c.display.copy(resolution = v)) },
        )
        val MIN_RATE = RunSetting(
            "min-rate", RunPage.DISPLAY, R.string.run_section_screen, R.string.run_min_rate, DisplaySettings.DEFAULT_MIN_RATE, ALL,
            { it.display.minRate }, { c, v -> c.copy(display = c.display.copy(minRate = v)) },
        )
        /** Not a website's: its browser may already draw. */
        val GRAPHICS = RunSetting<GraphicsChoice>(
            "graphics", RunPage.DISPLAY, R.string.run_section_screen, R.string.run_graphics,
            GraphicsChoice.Backend(me.phie.tawc.GraphicsBackend.LIBHYBRIS), setOf(TileKind.PROGRAM, TileKind.TERMINAL),
            { it.run.graphics }, { c, v -> c.copy(run = c.run.copy(graphics = v)) },
        )
        val BLUR = RunSetting(
            "blur", RunPage.DISPLAY, R.string.run_section_privacy, R.string.run_blur, false, ALL,
            { it.display.blurRecents }, { c, v -> c.copy(display = c.display.copy(blurRecents = v)) },
        )
        val KEYBOARD_BUTTON = RunSetting(
            "keyboard-button", RunPage.INPUT, R.string.run_section_keyboard, R.string.run_keyboard_button, KeyboardButtonMode.AUTOMATIC, WINDOWS,
            { it.run.keyboardButton }, { c, v -> c.copy(run = c.run.copy(keyboardButton = v)) },
        )
        val KEYBOARD_START = RunSetting(
            "keyboard-start", RunPage.INPUT, R.string.run_section_keyboard, R.string.run_keyboard_start, false, WINDOWS,
            { it.run.keyboardAtStart }, { c, v -> c.copy(run = c.run.copy(keyboardAtStart = v)) },
        )
        val TOUCH = RunSetting(
            "touch", RunPage.INPUT, R.string.run_section_touch, R.string.run_touch, PointerEmulation.DEFAULT, WINDOWS,
            { it.run.pointer }, { c, v -> c.copy(run = c.run.copy(pointer = v)) },
        )
        val PEN = RunSetting(
            "pen", RunPage.INPUT, R.string.run_section_touch, R.string.run_pen, true, WINDOWS,
            { it.run.penAsMouse }, { c, v -> c.copy(run = c.run.copy(penAsMouse = v)) },
        )
        private val POWER = BatteryRules()
        val FOREGROUND = RunSetting(
            "foreground", RunPage.POWER, R.string.run_section_in_use, R.string.run_foreground, POWER.foreground, ALL,
            { it.battery.foreground }, { c, v -> c.copy(battery = c.battery.copy(foreground = v)) },
        )
        val BACKGROUND = RunSetting(
            "background", RunPage.POWER, R.string.run_section_left, R.string.run_background, POWER.background, ALL,
            { it.battery.background }, { c, v -> c.copy(battery = c.battery.copy(background = v)) },
        )
        val AFTER = RunSetting(
            "after", RunPage.POWER, R.string.run_section_left, R.string.run_after, PowerMode.CLOSE, ALL,
            { it.battery.after }, { c, v -> c.copy(battery = c.battery.copy(after = v)) },
        )
        val AFTER_MINUTES = RunSetting(
            "after-minutes", RunPage.POWER, R.string.run_section_left, R.string.run_after_minutes, POWER.afterMinutes, ALL,
            { it.battery.afterMinutes }, { c, v -> c.copy(battery = c.battery.copy(afterMinutes = v)) },
        )
        val FORCE_CLOSE = RunSetting(
            "force-close", RunPage.POWER, R.string.run_section_left, R.string.run_force_close, POWER.forceClose, ALL,
            { it.battery.forceClose }, { c, v -> c.copy(battery = c.battery.copy(forceClose = v)) },
        )
        val CHARGING = RunSetting(
            "charging", RunPage.POWER, R.string.run_section_left, R.string.run_charging, POWER.onlyOnBattery, ALL,
            { it.battery.onlyOnBattery }, { c, v -> c.copy(battery = c.battery.copy(onlyOnBattery = v)) },
        )

        /** The three sizes behind the one row "App size". */
        val SCALES: List<RunSetting<Float>> = listOf(SCALE, SCALE_DESK, SCALE_MONITOR)

        /** In the order of their rows. */
        val all: List<RunSetting<*>> get() = RunLine.all.flatMap { it.settings }
    }
}
