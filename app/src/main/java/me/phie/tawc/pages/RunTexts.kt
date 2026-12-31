package me.phie.tawc.pages

import android.content.Context
import android.os.Build
import kotlin.math.abs
import kotlin.math.roundToInt
import me.phie.tawc.DeskFullscreen
import me.phie.tawc.GuiScale
import me.phie.tawc.PointerEmulation
import me.phie.tawc.R
import me.phie.tawc.RefreshRate
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.KeyboardButtonMode
import me.phie.tawc.launcher.StartFullscreen
import me.phie.tawc.levels.Chain
import me.phie.tawc.levels.Layer
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.RunLine
import me.phie.tawc.levels.RunSetting
import me.phie.tawc.levels.TileKind
import me.phie.tawc.ratesMhz
import me.phie.tawc.shownOn
import me.phie.tawc.ui.graphicsChoices
import me.phie.tawc.ui.graphicsDetail
import me.phie.tawc.ui.graphicsName

/** One thing a [RunSetting] can be. */
class RunOption(val value: Any, val name: String, val detail: String? = null)

/** What the pages about how apps run say. */
class RunTexts(private val context: Context) {
    private fun s(id: Int, vararg args: Any): String = if (args.isEmpty()) context.getString(id) else context.getString(id, *args)

    /** The rates of the display this is on, or empty where there is nothing to choose. */
    private val rates: List<Int> by lazy {
        val display = (context as? android.app.Activity)?.shownOn
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || display == null) emptyList()
        else display.ratesMhz().map(RefreshRate::hz).distinct().sorted().takeIf { it.size > 1 }.orEmpty()
    }

    /** Whether [line] makes sense on this device. */
    fun works(line: RunLine): Boolean = line.main !== RunSetting.MIN_RATE || rates.isNotEmpty()

    /** The values of a setting that has a slider; null: it has [options]. */
    fun steps(setting: RunSetting<*>): List<Any>? = when (setting) {
        in RunSetting.SCALES -> steps(Settings.MIN_OUTPUT_SCALE, Settings.MAX_OUTPUT_SCALE, Settings.OUTPUT_SCALE_STEP).map(Settings::snapOutputScale)
        RunSetting.TEXT -> steps(Settings.MIN_TERMINAL_SCALE, Settings.MAX_TERMINAL_SCALE, Settings.TERMINAL_SCALE_STEP).map(Settings::snapTerminalScale)
        RunSetting.RESOLUTION -> DisplaySettings.RESOLUTIONS
        RunSetting.MIN_RATE -> rates
        RunSetting.AFTER_MINUTES -> MINUTES
        else -> null
    }

    private fun steps(from: Float, to: Float, by: Float): List<Float> = (0..((to - from) / by).roundToInt()).map { from + it * by }

    /** The place of [value] among [steps]: another device may have chosen one in between. */
    fun nearest(steps: List<Any>, value: Any): Int {
        val v = (value as Number).toFloat()
        return steps.indices.minBy { abs((steps[it] as Number).toFloat() - v) }
    }

    /** What can be picked from a list, at the level of [chain]. */
    fun options(setting: RunSetting<*>, chain: Chain): List<RunOption> {
        val terminal = chain.kind == TileKind.TERMINAL
        return when (setting) {
            RunSetting.FULLSCREEN -> listOf(
                RunOption(StartFullscreen.OFF, s(R.string.run_off), s(R.string.run_fullscreen_off_detail)),
                RunOption(StartFullscreen.BARS, s(R.string.run_bars), if (terminal) null else s(R.string.run_bars_detail)),
            ) + if (terminal) emptyList() else listOf(RunOption(StartFullscreen.APP, s(R.string.run_f11), s(R.string.run_f11_detail)))
            RunSetting.DESK_FULLSCREEN -> listOf(RunOption(DeskFullscreen.OFF, s(R.string.run_off), s(R.string.run_desk_fullscreen_off_detail))) +
                if (terminal) listOf(RunOption(DeskFullscreen.BARS, s(R.string.run_bars)))
                else listOf(
                    RunOption(DeskFullscreen.BARS, s(R.string.run_bars), s(R.string.run_bars_detail)),
                    RunOption(DeskFullscreen.APP, s(R.string.run_f11), s(R.string.run_f11_detail)),
                )
            RunSetting.SCREEN_ON -> onOff(R.string.run_screen_on_on, R.string.run_screen_on_off)
            RunSetting.BLUR -> onOff(R.string.run_blur_on, R.string.run_blur_off)
            RunSetting.KEYBOARD_START -> onOff(R.string.run_keyboard_start_on, R.string.run_keyboard_start_off)
            RunSetting.GRAPHICS -> drivers(chain)
            RunSetting.KEYBOARD_BUTTON -> listOf(
                RunOption(KeyboardButtonMode.AUTOMATIC, s(R.string.run_keyboard_button_auto), s(R.string.run_keyboard_button_auto_detail)),
                RunOption(KeyboardButtonMode.ALWAYS, s(R.string.run_keyboard_button_always)),
                RunOption(KeyboardButtonMode.NEVER, s(R.string.run_keyboard_button_never)),
            )
            RunSetting.TOUCH -> listOf(
                RunOption(PointerEmulation.NONE, s(R.string.run_touch_none), s(R.string.run_touch_none_detail)),
                RunOption(PointerEmulation.HOVER, s(R.string.run_touch_hover), s(R.string.run_touch_hover_detail)),
                RunOption(PointerEmulation.FULL, s(R.string.run_touch_full), s(R.string.run_touch_full_detail)),
            )
            RunSetting.PEN -> listOf(
                RunOption(true, s(R.string.run_pen_mouse), s(R.string.run_pen_mouse_detail)),
                RunOption(false, s(R.string.run_pen_finger)),
            )
            RunSetting.FOREGROUND -> listOf(
                RunOption(PowerMode.NORMAL, s(R.string.run_full_speed)),
                RunOption(PowerMode.THROTTLED, s(R.string.run_slowed), s(R.string.run_slowed_detail)),
            )
            RunSetting.BACKGROUND -> listOf(
                RunOption(PowerMode.NORMAL, s(R.string.run_keep_running)),
                RunOption(PowerMode.THROTTLED, s(R.string.run_slow_down), s(R.string.run_slow_down_detail)),
                RunOption(PowerMode.PAUSE, s(R.string.run_pause), s(R.string.run_pause_detail)),
            )
            RunSetting.AFTER -> listOf(
                RunOption(PowerMode.NORMAL, s(R.string.run_after_nothing)),
                RunOption(PowerMode.THROTTLED, s(R.string.run_slow_down), s(R.string.run_slow_down_detail)),
                RunOption(PowerMode.PAUSE, s(R.string.run_pause), s(R.string.run_pause_detail)),
                RunOption(PowerMode.CLOSE, s(R.string.run_after_close), s(R.string.run_after_close_detail)),
            ).filter { it.value == PowerMode.NORMAL || (it.value as PowerMode) > chain.value(RunSetting.BACKGROUND) }
            RunSetting.FORCE_CLOSE -> listOf(
                RunOption(false, s(R.string.run_force_close_off), s(R.string.run_force_close_off_detail)),
                RunOption(true, s(R.string.run_force_close_on), s(R.string.run_force_close_on_detail)),
            )
            RunSetting.CHARGING -> listOf(RunOption(false, s(R.string.run_charging_same)), RunOption(true, s(R.string.run_charging_full)))
            else -> emptyList()
        }
    }

    private fun onOff(on: Int, off: Int) = listOf(RunOption(true, s(R.string.run_on), s(on)), RunOption(false, s(R.string.run_off), s(off)))

    private fun driver(choice: GraphicsChoice) = RunOption(choice, context.graphicsName(choice), context.graphicsDetail(choice))

    private fun drivers(chain: Chain): List<RunOption> =
        context.graphicsChoices(chain.kind == TileKind.PROGRAM, RunSetting.GRAPHICS.get(chain.own.choices)).map(::driver)

    /** What the background makes of the choice for later: never something lighter. */
    private fun after(chain: Chain, above: Boolean): PowerMode {
        val mode = chain.value(RunSetting.AFTER, above)
        return if (mode > chain.value(RunSetting.BACKGROUND, above)) mode else PowerMode.NORMAL
    }

    /** The value [setting] has at the level of [chain], or [above] it, in words. */
    fun value(setting: RunSetting<*>, chain: Chain, above: Boolean = false): String = when (setting) {
        in RunSetting.SCALES -> scale(setting, chain, above)
        RunSetting.AFTER -> {
            val time = minutes(chain.value(RunSetting.AFTER_MINUTES, above))
            when (after(chain, above)) {
                PowerMode.NORMAL -> s(R.string.run_after_nothing)
                PowerMode.THROTTLED -> s(R.string.run_after_slow_in, time)
                PowerMode.PAUSE -> s(R.string.run_after_pause_in, time)
                PowerMode.CLOSE -> s(R.string.run_after_close_in, time)
            }
        }
        RunSetting.GRAPHICS -> driver(chain.value(RunSetting.GRAPHICS, above)).name
        else -> {
            val v = chain.value(setting, above)
            if (steps(setting) != null) step(setting, v) else name(setting, v, chain)
        }
    }

    private fun name(setting: RunSetting<*>, value: Any, chain: Chain): String {
        val options = options(setting, chain)
        options.firstOrNull { it.value == value }?.let { return it.name }
        // F11 means nothing to a terminal: its bars go.
        return if (value == StartFullscreen.APP || value == DeskFullscreen.APP) s(R.string.run_bars) else ""
    }

    /** What the option [current] of a list is, for the value that counts. */
    fun optionOf(setting: RunSetting<*>, chain: Chain): Any = when (setting) {
        RunSetting.AFTER -> after(chain, false)
        else -> chain.value(setting).let {
            if (chain.kind != TileKind.TERMINAL) it
            else if (it == StartFullscreen.APP) StartFullscreen.BARS
            else if (it == DeskFullscreen.APP) DeskFullscreen.BARS
            else it
        }
    }

    /** One of [steps] in words. */
    fun step(setting: RunSetting<*>, value: Any): String = when (setting) {
        in RunSetting.SCALES -> Settings.formatOutputScale(value as Float)
        RunSetting.TEXT -> s(R.string.run_percent, ((value as Float) * 100).roundToInt())
        RunSetting.RESOLUTION -> s(R.string.run_percent, value as Int)
        RunSetting.MIN_RATE -> s(R.string.run_hz, rates.firstOrNull { it >= (value as Int) } ?: rates.lastOrNull() ?: value as Int)
        RunSetting.AFTER_MINUTES -> minutes(value as Int)
        else -> value.toString()
    }

    /** What a step of a slider means. */
    fun stepDetail(setting: RunSetting<*>, value: Any): String? = when (setting) {
        RunSetting.RESOLUTION -> when {
            value as Int >= 100 -> s(R.string.run_resolution_full)
            value > 60 -> s(R.string.run_resolution_mid)
            else -> s(R.string.run_resolution_low)
        }
        RunSetting.MIN_RATE -> s(if (value as Int >= 60) R.string.run_min_rate_fast else R.string.run_min_rate_slow)
        else -> null
    }

    private fun minutes(m: Int): String =
        if (m >= 60 && m % 60 == 0) context.resources.getQuantityString(R.plurals.run_hours, m / 60, m / 60)
        else context.resources.getQuantityString(R.plurals.run_minutes, m, m)

    // ---- App size -------------------------------------------------------

    /** The scale in effect; null: automatic on a monitor while none is connected. */
    fun scaleOf(setting: RunSetting<*>, chain: Chain, above: Boolean = false): Float? = when (setting) {
        RunSetting.SCALE -> chain.value(RunSetting.SCALE, above).takeIf { it != GuiScale.AUTOMATIC } ?: Screens.main().automatic
        RunSetting.SCALE_DESK -> {
            // The usual one of this level, whatever is above it.
            val usual = scaleOf(RunSetting.SCALE, chain) ?: Screens.main().automatic
            GuiScale.withKeyboardAndMouse(usual, chain.value(RunSetting.SCALE_DESK, above))
        }
        else -> chain.value(RunSetting.SCALE_MONITOR, above).takeIf { it != GuiScale.AUTOMATIC } ?: Screens.external()?.automatic
    }

    private fun scale(setting: RunSetting<*>, chain: Chain, above: Boolean): String {
        val now = scaleOf(setting, chain, above)?.let(Settings::formatOutputScale)
        val auto = chain.value(setting, above) == GuiScale.AUTOMATIC
        return if (!auto) now.orEmpty() else if (now == null) s(R.string.run_scale_automatic) else s(R.string.run_scale_automatic_is, now)
    }

    // ---- where from -----------------------------------------------------

    fun nameOf(layer: Layer): String = when (layer.what) {
        Layer.What.EVERYWHERE -> s(R.string.run_everywhere)
        Layer.What.TERMINALS -> s(R.string.run_terminals)
        Layer.What.WEBSITES -> s(R.string.run_websites)
        Layer.What.CHROMIUM -> s(R.string.run_chromium)
        else -> layer.name
    }

    /** "Same as ..." for what [layer] decides; null: nobody does, so the default counts. */
    fun sameAs(layer: Layer?): String = when (layer?.what) {
        null, Layer.What.EVERYWHERE -> s(R.string.run_same_everywhere)
        Layer.What.TERMINALS -> s(R.string.run_usual_terminals)
        Layer.What.WEBSITES -> s(R.string.run_usual_websites)
        Layer.What.CHROMIUM -> s(R.string.run_usual_chromium)
        else -> s(R.string.run_same_as, layer.name)
    }

    /** What the row of [line] says below its name. [below]: who has it differently, for all of TAWC. */
    fun detail(line: RunLine, chain: Chain, below: List<Layer>): String {
        val names = below.filter { line.isIn(it.choices) }.map { it.name }
        if (chain.level == Level.Everywhere) {
            val different = when {
                names.isEmpty() -> ""
                names.size <= 2 -> s(R.string.run_different_in, names.joinToString(", "))
                else -> context.resources.getQuantityString(R.plurals.run_different_more, names.size - 2, names.size - 2, names.take(2).joinToString(", "))
            }
            if (line !== RunLine.SCALE) return different
            val others = s(R.string.run_scale_others, bare(RunSetting.SCALE_DESK, chain), bare(RunSetting.SCALE_MONITOR, chain))
            return if (different.isEmpty()) others else "$others\n$different"
        }
        return if (line.isOwn(chain)) s(R.string.run_set_here) else sameAs(chain.from(line.main))
    }

    private fun bare(setting: RunSetting<*>, chain: Chain) =
        scaleOf(setting, chain)?.let(Settings::formatOutputScale) ?: s(R.string.run_scale_automatic).lowercase()

    fun pageName(page: me.phie.tawc.levels.RunPage): Int = when (page) {
        me.phie.tawc.levels.RunPage.DISPLAY -> R.string.run_page_display
        me.phie.tawc.levels.RunPage.INPUT -> R.string.run_page_input
        me.phie.tawc.levels.RunPage.POWER -> R.string.run_page_power
    }

    private companion object {
        val MINUTES = listOf(1, 2, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, 360, 480, 720, 1440)
    }
}
