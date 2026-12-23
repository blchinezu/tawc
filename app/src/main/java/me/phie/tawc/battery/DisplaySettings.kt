package me.phie.tawc.battery

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import me.phie.tawc.Settings
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.LauncherStore
import org.json.JSONObject

/**
 * How the windows of one distro ([me.phie.tawc.install.Installation.display])
 * or one app ([me.phie.tawc.launcher.EntryFields.display]) are drawn; see
 * notes/battery.md. Null: the distro's choice for an app; for a distro full
 * resolution and the app-wide GUI scale.
 */
data class DisplaySettings(
    /** Percent of the screen's pixels per side. */
    val resolution: Int? = null,
    val guiScale: Float? = null,
) {
    val isEmpty: Boolean get() = this == DisplaySettings()

    fun toJson(): JSONObject = JSONObject().apply {
        resolution?.let { put("resolution", it) }
        guiScale?.let { put("guiScale", it.toDouble()) }
    }

    companion object {
        val RESOLUTIONS = (50..100 step 5).toList()

        /** Values this build can't use are dropped: the default applies. */
        fun fromJson(o: JSONObject?): DisplaySettings? {
            if (o == null) return null
            return DisplaySettings(
                resolution = (o.opt("resolution") as? Number)?.toInt()?.takeIf { it in RESOLUTIONS.first()..RESOLUTIONS.last() },
                guiScale = (o.opt("guiScale") as? Number)?.toFloat()
                    ?.takeIf { it in Settings.MIN_OUTPUT_SCALE..Settings.MAX_OUTPUT_SCALE }?.let(Settings::snapOutputScale),
            ).takeUnless { it.isEmpty }
        }
    }
}

/** [DisplaySettings] of one window as the compositor takes them. */
data class WindowScale(
    /** 0 follows the app-wide [Settings.outputScale]. */
    val gui: Float,
    /** Pixels drawn per screen pixel; Android scales the picture up. */
    val resolution: Float,
) {
    /** Screen pixels per Wayland logical pixel. */
    val screen: Float get() = if (gui > 0f) gui else Settings.outputScale

    companion object {
        val DEFAULT = WindowScale(0f, 1f)

        /** Counts changes to a distro's choices; an app's are in [LauncherStore.writes]. */
        val changes = MutableStateFlow(0)

        /** [layers] from the strongest to the weakest: the app's, the distro's. */
        fun of(vararg layers: DisplaySettings?): WindowScale = WindowScale(
            gui = layers.firstNotNullOfOrNull { it?.guiScale } ?: DEFAULT.gui,
            resolution = layers.firstNotNullOfOrNull { it?.resolution }?.let { it / 100f } ?: DEFAULT.resolution,
        )

        /** Reads both files; call off the main thread. */
        fun load(context: Context, installId: String, entryId: String): WindowScale = runCatching {
            of(
                LauncherStore(context).load(installId)?.fields(entryId)?.display,
                InstallationStore(context).load(installId)?.display,
            )
        }.getOrDefault(DEFAULT)
    }
}
