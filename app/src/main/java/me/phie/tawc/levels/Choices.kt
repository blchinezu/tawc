package me.phie.tawc.levels

import me.phie.tawc.GraphicsBackend
import me.phie.tawc.GuiScale
import me.phie.tawc.Settings
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.install.Installation
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.StartFullscreen
import me.phie.tawc.terminal.TerminalChoices

/** Everything one level says about how programs run; what is null isn't set there (notes/levels.md). */
data class Choices(
    val battery: BatterySettings = BatterySettings(),
    val display: DisplaySettings = DisplaySettings(),
    val run: RunChoices = RunChoices(),
) {
    fun into(inst: Installation): Installation = inst.copy(
        battery = battery.takeUnless { it.isEmpty },
        display = display.takeUnless { it.isEmpty },
        run = run.takeUnless { it.isEmpty },
    )

    /** A tile's own; a [terminal] window has some under other names ([TerminalChoices]). */
    fun into(f: EntryFields, terminal: Boolean): EntryFields {
        val term = if (!terminal) f.term else (f.term ?: TerminalChoices()).copy(
            hideBars = run.fullscreen?.let { it != StartFullscreen.OFF },
            keepScreenOn = run.keepScreenOn,
        ).takeUnless { it.isEmpty }
        return f.copy(
            battery = battery.takeUnless { it.isEmpty },
            display = display.takeUnless { it.isEmpty },
            graphics = run.graphics?.key,
            // The old GPU checkbox lives on in [graphics] ([GraphicsChoice.of]).
            zinkGpu = null,
            pointer = run.pointer?.key,
            pen = run.penAsMouse?.let(RunChoices::penKey),
            keyboardButton = run.keyboardButton?.key,
            fullscreen = if (terminal) f.fullscreen else run.fullscreen?.key,
            keepScreenOn = if (terminal) f.keepScreenOn else run.keepScreenOn,
            keyboardAtStart = run.keyboardAtStart,
            term = term,
        )
    }

    companion object {
        fun of(inst: Installation?): Choices = Choices(
            inst?.battery ?: BatterySettings(), inst?.display ?: DisplaySettings(), inst?.run ?: RunChoices(),
        )

        /** [chromium] and [driver] read its old GPU checkbox. */
        fun of(f: EntryFields?, terminal: Boolean, chromium: Boolean = false, driver: GraphicsBackend? = null): Choices {
            val run = RunChoices.of(f).copy(graphics = GraphicsChoice.of(f?.graphics, f?.zinkGpu, chromium, driver))
            val term = f?.term
            return Choices(
                f?.battery ?: BatterySettings(), f?.display ?: DisplaySettings(),
                if (!terminal) run else run.copy(
                    fullscreen = term?.hideBars?.let { if (it) StartFullscreen.BARS else StartFullscreen.OFF },
                    keepScreenOn = term?.keepScreenOn,
                ),
            )
        }

        /** For all of TAWC. There what is set is what counts, also when it is the default. */
        fun everywhere(): Choices {
            val more = Settings.everywhere
            return Choices(
                more.battery ?: BatterySettings(),
                (more.display ?: DisplaySettings()).copy(
                    guiScale = Settings.guiScale ?: GuiScale.AUTOMATIC,
                    externalGuiScale = Settings.externalGuiScale ?: GuiScale.AUTOMATIC,
                    deskGuiScale = Settings.deskGuiScale ?: GuiScale.AUTOMATIC,
                    textScale = Settings.terminalScale,
                    deskFullscreen = Settings.deskFullscreen,
                ),
                (more.run ?: RunChoices()).copy(
                    graphics = GraphicsChoice.Backend(Settings.graphicsBackend),
                    pointer = Settings.pointerEmulation,
                    penAsMouse = Settings.penAsMouse,
                ),
            )
        }

        /** Stores [new] as those of [everywhere]; open windows hear of it through [Levels.changed]. */
        internal fun saveEverywhere(new: Choices) {
            val d = new.display
            Settings.guiScale = d.guiScale?.takeIf { it != GuiScale.AUTOMATIC }
            Settings.externalGuiScale = d.externalGuiScale?.takeIf { it != GuiScale.AUTOMATIC }
            Settings.deskGuiScale = d.deskGuiScale?.takeIf { it != GuiScale.AUTOMATIC }
            d.textScale?.let { Settings.terminalScale = it }
            d.deskFullscreen?.let { Settings.deskFullscreen = it }
            (new.run.graphics as? GraphicsChoice.Backend)?.let { Settings.graphicsBackend = it.backend }
            new.run.pointer?.let { Settings.pointerEmulation = it }
            new.run.penAsMouse?.let { Settings.penAsMouse = it }
            Settings.everywhere = Everywhere(
                new.battery.takeUnless { it.isEmpty },
                DisplaySettings(resolution = d.resolution, minRate = d.minRate, blurRecents = d.blurRecents).takeUnless { it.isEmpty },
                new.run.copy(graphics = null, pointer = null, penAsMouse = null).takeUnless { it.isEmpty },
            )
        }
    }
}
