package me.phie.tawc.levels

import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import org.json.JSONObject

/**
 * What all programs do unless their distro or they themselves say otherwise
 * ([me.phie.tawc.Settings.everywhere]). Settings that TAWC as a whole always
 * had (GUI scales, terminal text, graphics driver, touch, pen, fullscreen with
 * keyboard and mouse) stay where they are; [Choices.everywhere] has both.
 */
data class Everywhere(
    val battery: BatterySettings? = null,
    /** Only resolution, refresh rate and blur. */
    val display: DisplaySettings? = null,
    /** Without graphics driver, touch and pen. */
    val run: RunChoices? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        battery?.let { put("battery", it.toJson()) }
        display?.let { put("display", it.toJson()) }
        run?.let { put("run", it.toJson()) }
    }

    companion object {
        fun parse(text: String?): Everywhere {
            val o = runCatching { JSONObject(text ?: return Everywhere()) }.getOrNull() ?: return Everywhere()
            return Everywhere(
                BatterySettings.fromJson(o.optJSONObject("battery")),
                DisplaySettings.fromJson(o.optJSONObject("display")),
                RunChoices.fromJson(o.optJSONObject("run")),
            )
        }
    }
}
