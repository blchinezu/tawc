package me.phie.tawc.battery

import me.phie.tawc.Settings
import org.json.JSONObject

/** What happens to an app, from lightest to strictest. */
enum class PowerMode(val key: String) {
    NORMAL("normal"),
    THROTTLED("throttled"),
    PAUSE("pause"),
    CLOSE("close");

    companion object {
        fun of(key: String?): PowerMode? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Battery choices for all of TAWC ([me.phie.tawc.levels.Everywhere.battery]),
 * one distro ([me.phie.tawc.install.Installation.battery]) or one app ([me.phie.tawc.launcher.EntryFields.battery]); see
 * notes/battery.md. Null: as the level above has it (notes/levels.md).
 */
data class BatterySettings(
    val foreground: PowerMode? = null,
    val background: PowerMode? = null,
    /** Minutes in the background until [after]. */
    val afterMinutes: Int? = null,
    /** [PowerMode.NORMAL]: no change. */
    val after: PowerMode? = null,
    /** An app that doesn't close when asked is ended. */
    val forceClose: Boolean? = null,
    val onlyOnBattery: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == BatterySettings()

    fun toJson(): JSONObject = JSONObject().apply {
        foreground?.let { put("foreground", it.key) }
        background?.let { put("background", it.key) }
        afterMinutes?.let { put("afterMinutes", it) }
        after?.let { put("after", it.key) }
        forceClose?.let { put("forceClose", it) }
        onlyOnBattery?.let { put("onlyOnBattery", it) }
    }

    companion object {
        val FOREGROUND_MODES = listOf(PowerMode.NORMAL, PowerMode.THROTTLED)
        val BACKGROUND_MODES = listOf(PowerMode.NORMAL, PowerMode.THROTTLED, PowerMode.PAUSE)
        val MINUTES = 1..24 * 60

        /** What terminals do unless their tile or the Terminal tile says otherwise, whatever the distro
         *  has: connections stay and work goes on. */
        val TERMINAL = BatterySettings(background = PowerMode.THROTTLED, after = PowerMode.NORMAL)

        /** Values this build can't use are dropped: the default applies. */
        fun fromJson(o: JSONObject?): BatterySettings? {
            if (o == null) return null
            fun mode(key: String, allowed: List<PowerMode>) = PowerMode.of(o.opt(key) as? String)?.takeIf { it in allowed }
            return BatterySettings(
                foreground = mode("foreground", FOREGROUND_MODES),
                background = mode("background", BACKGROUND_MODES),
                afterMinutes = (o.opt("afterMinutes") as? Number)?.toInt()?.takeIf { it in MINUTES },
                after = mode("after", PowerMode.entries),
                forceClose = o.opt("forceClose") as? Boolean,
                onlyOnBattery = o.opt("onlyOnBattery") as? Boolean,
            ).takeUnless { it.isEmpty }
        }
    }
}

/** [BatterySettings] with every choice made. */
data class BatteryRules(
    val foreground: PowerMode = PowerMode.NORMAL,
    val background: PowerMode = PowerMode.PAUSE,
    val afterMinutes: Int = 60,
    private val chosenAfter: PowerMode = PowerMode.CLOSE,
    val forceClose: Boolean = false,
    val onlyOnBattery: Boolean = false,
) {
    /** Never lighter than [background]. */
    val after: PowerMode get() = maxOf(chosenAfter, background)

    companion object {
        /** [layers] from the strongest to the weakest: the app's, for a website its browser's, for a terminal the Terminal tile's and [BatterySettings.TERMINAL], the distro's. Below them [everywhere]. */
        fun of(vararg layers: BatterySettings?, everywhere: BatterySettings? = Settings.everywhere.battery): BatteryRules {
            fun <T> pick(default: T, value: (BatterySettings) -> T?): T =
                layers.firstNotNullOfOrNull { it?.let(value) } ?: everywhere?.let(value) ?: default
            val d = BatteryRules()
            return BatteryRules(
                foreground = pick(d.foreground) { it.foreground },
                background = pick(d.background) { it.background },
                afterMinutes = pick(d.afterMinutes) { it.afterMinutes },
                chosenAfter = pick(d.chosenAfter) { it.after },
                forceClose = pick(d.forceClose) { it.forceClose },
                onlyOnBattery = pick(d.onlyOnBattery) { it.onlyOnBattery },
            )
        }

        /** For an app whose windows belong to several entries: the lightest. */
        fun lightest(rules: List<BatteryRules>): BatteryRules = rules.reduceOrNull { a, b ->
            BatteryRules(
                foreground = minOf(a.foreground, b.foreground),
                background = minOf(a.background, b.background),
                afterMinutes = maxOf(a.afterMinutes, b.afterMinutes),
                chosenAfter = minOf(a.after, b.after),
                forceClose = a.forceClose && b.forceClose,
                onlyOnBattery = a.onlyOnBattery || b.onlyOnBattery,
            )
        } ?: BatteryRules()
    }
}
