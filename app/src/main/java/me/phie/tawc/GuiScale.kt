package me.phie.tawc

import kotlin.math.floor

/**
 * A chosen GUI scale is a number of screen pixels per Wayland logical pixel,
 * or [AUTOMATIC]. Null where nothing is chosen: the next level decides
 * (app, distro, Settings, then automatic). See notes/battery.md "GUI scale".
 */
object GuiScale {
    const val AUTOMATIC = 0f

    /** How it is saved in a distro's and an app's choices. */
    private const val AUTOMATIC_JSON = "auto"

    /** Android's density of a display that shows things at their plain size. */
    private const val PLAIN_DENSITY = 160f

    /** Room every window gets across the display's short side, in logical
     *  pixels. Zen needs 450. */
    private const val MIN_SHORT_SIDE = 540

    /**
     * As large as Android's own apps on a display of [densityDpi], in steps
     * of [Settings.OUTPUT_SCALE_STEP], but no larger than leaves
     * [MIN_SHORT_SIDE] of its [shortSide] pixels. An [external] display never
     * goes below 1: Android's density for a common monitor is lower than that,
     * too small for desktop programs.
     */
    fun automatic(densityDpi: Int, shortSide: Int, external: Boolean): Float {
        if (densityDpi <= 0 || shortSide <= 0) return if (external) 1f else Settings.DEFAULT_OUTPUT_SCALE
        val step = Settings.OUTPUT_SCALE_STEP
        val roomy = floor(shortSide.toFloat() / MIN_SHORT_SIDE / step) * step
        val scale = Settings.snapOutputScale(densityDpi / PLAIN_DENSITY).coerceAtMost(roomy)
        return scale.coerceIn(if (external) 1f else Settings.MIN_OUTPUT_SCALE, Settings.MAX_OUTPUT_SCALE)
    }

    /** The first of [choices], strongest first; null while it is automatic
     *  and [automatic] isn't known. */
    fun resolve(automatic: Float?, vararg choices: Float?): Float? =
        (choices.firstOrNull { it != null } ?: AUTOMATIC).takeIf { it != AUTOMATIC } ?: automatic

    fun toJson(choice: Float): Any = if (choice == AUTOMATIC) AUTOMATIC_JSON else choice.toDouble()

    /** Null for what this build can't use. */
    fun fromJson(value: Any?): Float? = when (value) {
        AUTOMATIC_JSON -> AUTOMATIC
        is Number -> value.toFloat().takeIf { it in Settings.MIN_OUTPUT_SCALE..Settings.MAX_OUTPUT_SCALE }?.let(Settings::snapOutputScale)
        else -> null
    }
}
