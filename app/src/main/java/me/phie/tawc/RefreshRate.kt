package me.phie.tawc

import kotlin.math.roundToInt

/** Display refresh-rate selection, in mHz (the unit of `wl_output.mode`). */
internal object RefreshRate {
    /** Rates outside this window are display bugs, not modes to use. */
    private const val MIN_PLAUSIBLE_MHZ = 10_000
    private const val MAX_PLAUSIBLE_MHZ = 240_000
    const val MAX_HZ = MAX_PLAUSIBLE_MHZ / 1000

    /** [hz] in mHz, or null if implausible. */
    fun usableMhz(hz: Float): Int? =
        (hz * 1000f).roundToInt().takeIf { it in MIN_PLAUSIBLE_MHZ..MAX_PLAUSIBLE_MHZ }

    /** Fastest plausible rate among [ratesHz], or null if none is. */
    fun maxUsableMhz(ratesHz: List<Float>): Int? = ratesHz.mapNotNull(::usableMhz).maxOrNull()

    /** As shown to people: 59.94 is 60. */
    fun hz(mhz: Int): Int = (mhz / 1000f).roundToInt()

    /**
     * The fastest of [ratesMhz] without input: half of the display's, or the
     * one it has below that, but none below the usual 60 Hz. Without one, the
     * slowest above. `Speed::most` in compositor/src/display_speed.rs.
     */
    fun unusedMhz(ratesMhz: List<Int>): Int {
        val fastest = ratesMhz.maxOrNull() ?: return 0
        val usual = ratesMhz.filter { it >= 59_000 }
        return usual.filter { it * 2 <= fastest + fastest / 100 }.maxOrNull() ?: usual.minOrNull() ?: fastest
    }

    /** Those of [ratesMhz] that are no slower than [minHz]; the fastest is
     *  always one of them. */
    fun from(minHz: Int, ratesMhz: List<Int>): List<Int> =
        ratesMhz.filter { hz(it) >= minHz }.ifEmpty { listOfNotNull(ratesMhz.maxOrNull()) }
}
