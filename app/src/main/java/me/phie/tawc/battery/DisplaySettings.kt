package me.phie.tawc.battery

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import me.phie.tawc.DeskFullscreen
import me.phie.tawc.GuiScale
import me.phie.tawc.RefreshRate
import me.phie.tawc.Screen
import me.phie.tawc.Settings
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApps
import org.json.JSONObject

/**
 * How windows are drawn, for all of TAWC ([me.phie.tawc.levels.Everywhere.display]),
 * one distro ([me.phie.tawc.install.Installation.display]) or one app
 * ([me.phie.tawc.launcher.EntryFields.display]); see notes/battery.md. Null: as
 * the level above has it (notes/levels.md).
 */
data class DisplaySettings(
    /** Percent of the screen's pixels per side. */
    val resolution: Int? = null,
    /** On the main screen; a scale or [GuiScale.AUTOMATIC]. */
    val guiScale: Float? = null,
    /** On any other display. */
    val externalGuiScale: Float? = null,
    /** On the main screen with keyboard and mouse; a scale, [GuiScale.AUTOMATIC] or [GuiScale.OFF]. */
    val deskGuiScale: Float? = null,
    /** In Hz: the display doesn't get slower for a still window. */
    val minRate: Int? = null,
    /** In Android's recent apps ([me.phie.tawc.RecentsBlur]). */
    val blurRecents: Boolean? = null,
    /** Multiplies a terminal's text size, as [Settings.terminalScale]. */
    val textScale: Float? = null,
    /** On the main screen with keyboard and mouse. */
    val deskFullscreen: DeskFullscreen? = null,
) {
    val isEmpty: Boolean get() = this == DisplaySettings()

    /** What is the same on every device: scales, resolution and refresh
     *  rate fit one screen, so they stay there. */
    val synced: DisplaySettings get() = DisplaySettings(blurRecents = blurRecents, deskFullscreen = deskFullscreen)

    /** These, but what is [synced] as [theirs] has it. */
    fun withSynced(theirs: DisplaySettings?): DisplaySettings =
        copy(blurRecents = theirs?.blurRecents, deskFullscreen = theirs?.deskFullscreen)

    fun toJson(): JSONObject = JSONObject().apply {
        resolution?.let { put("resolution", it) }
        guiScale?.let { put("guiScale", GuiScale.toJson(it)) }
        externalGuiScale?.let { put("externalGuiScale", GuiScale.toJson(it)) }
        deskGuiScale?.let { put("deskGuiScale", GuiScale.toJson(it)) }
        minRate?.let { put("minRate", it) }
        blurRecents?.let { put("blurRecents", it) }
        textScale?.let { put("textScale", Settings.formatTerminalScale(it).toDouble()) }
        deskFullscreen?.let { put("deskFullscreen", it.key) }
    }

    companion object {
        val RESOLUTIONS = (50..100 step 5).toList()

        /** In Hz; a display without it takes its next faster one. */
        const val DEFAULT_MIN_RATE = 24

        /** Values this build can't use are dropped: the default applies. */
        fun fromJson(o: JSONObject?): DisplaySettings? {
            if (o == null) return null
            return DisplaySettings(
                resolution = (o.opt("resolution") as? Number)?.toInt()?.takeIf { it in RESOLUTIONS.first()..RESOLUTIONS.last() },
                guiScale = GuiScale.fromJson(o.opt("guiScale")),
                externalGuiScale = GuiScale.fromJson(o.opt("externalGuiScale")),
                deskGuiScale = GuiScale.fromJson(o.opt("deskGuiScale"), canBeOff = true),
                // Another device may have made it: any plausible one will do.
                minRate = (o.opt("minRate") as? Number)?.toInt()?.takeIf { it in 1..RefreshRate.MAX_HZ },
                blurRecents = o.opt("blurRecents") as? Boolean,
                textScale = (o.opt("textScale") as? Number)?.toFloat()?.let(Settings::snapTerminalScale),
                deskFullscreen = DeskFullscreen.fromKeyOrNull(o.opt("deskFullscreen") as? String),
            ).takeUnless { it.isEmpty }
        }
    }
}

/** [DisplaySettings] of one window with every default filled in, but for the
 *  GUI scales: those depend on the display it is on. */
data class WindowScale(
    /** As in [DisplaySettings]; null is the app-wide one. */
    val gui: Float? = null,
    val externalGui: Float? = null,
    val deskGui: Float? = null,
    /** Pixels drawn per screen pixel; Android scales the picture up. */
    val resolution: Float = 1f,
    /** In Hz. */
    val minRate: Int = DisplaySettings.DEFAULT_MIN_RATE,
    val blurRecents: Boolean = false,
    /** Of a terminal's text; null: the app-wide one. */
    val text: Float? = null,
    /** With keyboard and mouse; null: the app-wide one. */
    val deskFullscreen: DeskFullscreen? = null,
) {
    /** Screen pixels per Wayland logical pixel on [screen]. */
    fun guiOn(
        screen: Screen,
        appWide: Float? = Settings.guiScaleFor(screen),
        appWideDesk: Float? = if (screen.desk) Settings.deskGuiScale else null,
    ): Float {
        val usual = GuiScale.resolve(screen.automatic, choiceOn(screen), appWide) ?: screen.automatic
        return if (screen.desk) GuiScale.withKeyboardAndMouse(usual, deskGui, appWideDesk) else usual
    }

    /** The same for the compositor: 0 is the app-wide one of the main
     *  screen, which it has ([Settings.outputScale]). */
    fun ownGuiOn(
        screen: Screen,
        appWide: Float? = Settings.guiScaleFor(screen),
        appWideDesk: Float? = if (screen.desk) Settings.deskGuiScale else null,
    ): Float {
        val follows = !screen.external && gui == null && (!screen.desk || deskGui == null)
        return if (follows) 0f else guiOn(screen, appWide, appWideDesk)
    }

    private fun choiceOn(screen: Screen): Float? = if (screen.external) externalGui else gui

    /** What a window on [screen] does; [fills]: it has the screen to itself. */
    fun deskFullscreenOn(screen: Screen, fills: Boolean): DeskFullscreen =
        if (screen.desk && fills) deskFullscreen ?: Settings.deskFullscreen else DeskFullscreen.OFF

    /** A lower one would look coarse on a monitor, and saves little there. */
    fun resolutionOn(screen: Screen): Float = if (screen.external) 1f else resolution

    companion object {
        val DEFAULT = WindowScale()

        /** Counts changes to a distro's and the app-wide choices; an app's are in [LauncherStore.writes]. */
        val changes = MutableStateFlow(0)

        /** [layers] from the strongest to the weakest: the app's, for a website its browser's, the distro's. Below
         *  them [everywhere]. What has an app-wide setting of its own in [Settings] stays null here without a choice. */
        fun of(vararg layers: DisplaySettings?, everywhere: DisplaySettings? = Settings.everywhere.display): WindowScale {
            fun <T> pick(value: (DisplaySettings) -> T?): T? = layers.firstNotNullOfOrNull { it?.let(value) }
            fun <T> pick(default: T, value: (DisplaySettings) -> T?): T = pick(value) ?: everywhere?.let(value) ?: default
            return WindowScale(
                gui = pick { it.guiScale },
                externalGui = pick { it.externalGuiScale },
                deskGui = pick { it.deskGuiScale },
                resolution = pick(100) { it.resolution } / 100f,
                minRate = pick(DEFAULT.minRate) { it.minRate },
                blurRecents = pick(DEFAULT.blurRecents) { it.blurRecents },
                text = pick { it.textScale },
                deskFullscreen = pick { it.deskFullscreen },
            )
        }

        /** Reads files; call off the main thread. */
        fun load(context: Context, installId: String, entryId: String): WindowScale = runCatching {
            val inst = InstallationStore(context).load(installId)
            val store = LauncherStore(context).load(installId)
            val browser = inst?.let { WebApps.followed(context, it, entryId) }
            of(LauncherStore(context).fields(installId, entryId)?.display, browser?.let { store?.fields(it)?.display }, inst?.display)
        }.getOrDefault(DEFAULT)
    }
}
