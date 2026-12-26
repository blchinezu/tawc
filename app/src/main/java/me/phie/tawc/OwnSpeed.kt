package me.phie.tawc

/**
 * The slowest display rate that does for a window, from how often it draws:
 * compositor/src/display_speed.rs for TAWC's own windows, which show no
 * videos. Only input gets more than half of the fastest rate. [rates] are
 * the display's, in mHz; times in ms.
 */
internal class OwnSpeed(rates: List<Int>, startMs: Long) {
    /** For input; motion; a terminal at work; a status line; a caret. */
    private enum class Need { FULL, USUAL, SOME, FEW, STILL }

    private val rates = rates.sorted()
    private val draws = ArrayDeque<Long>()
    private var need = Need.FULL
    private var inputMs = startMs
    private var sinceMs = startMs
    private var judgedMs = startMs

    /** So many refreshes in a row drew. */
    private var run = 0

    /** The most without input. */
    private val most = RefreshRate.unusedMhz(rates)

    /** What to ask for, 0 for the fastest. */
    val mhz: Int
        get() = when (need) {
            Need.FULL -> 0
            Need.USUAL -> atMost(usualMhz)
            Need.SOME -> atMost(atLeast(29_500))
            Need.FEW -> atMost(atLeast(19_500))
            Need.STILL -> atMost(atLeast(1))
        }

    /** The one near 60 Hz, 0 if there is none. */
    val usualMhz: Int get() = rates.firstOrNull { it in 59_000..61_000 && it < rates.last() } ?: 0

    private fun atMost(mhz: Int): Int = (if (mhz == 0) most else minOf(mhz, most)).takeIf { it < (rates.lastOrNull() ?: 0) } ?: 0

    private fun atLeast(least: Int): Int = rates.firstOrNull { it >= least && it < rates.last() } ?: 0

    /** True: the display is too slow for that. */
    fun input(nowMs: Long): Boolean {
        inputMs = nowMs
        if (need == Need.FULL) return false
        change(Need.FULL, nowMs)
        return true
    }

    /** The window draws. True: [check] now. */
    fun drew(nowMs: Long): Boolean {
        val gap = draws.lastOrNull()?.let { nowMs - it }
        // One and a half refreshes.
        run = if (gap != null && gap * mhz < 1_500_000) run + 1 else 1
        while (draws.isNotEmpty() && nowMs - draws.first() >= LOOK_BACK_MS) draws.removeFirst()
        draws.addLast(nowMs)
        return tooSlow()
    }

    private fun tooSlow() = when (need) {
        Need.STILL -> run >= 2
        Need.FEW, Need.SOME -> run >= 6
        else -> false
    }

    /** Look at what was drawn. Returns after how many ms to do so again
     *  even if nothing happens, or null. */
    fun check(nowMs: Long): Long? {
        if (tooSlow()) {
            change(if (need == Need.STILL) Need.FEW else Need.USUAL, nowMs)
        } else if (nowMs - judgedMs >= SECOND_MS) {
            judgedMs = nowMs
            val next = judge(nowMs)
            if (next != need) change(next, nowMs)
        }
        return if (need == Need.STILL) null else judgedMs + SECOND_MS - nowMs
    }

    private fun judge(nowMs: Long): Need {
        if (nowMs - inputMs < LOOK_BACK_MS) return need
        val second = draws.count { nowMs - it < SECOND_MS }
        if (second <= if (need == Need.STILL) 7 else 5) return Need.STILL
        if (nowMs - sinceMs < LOOK_BACK_MS) return need
        val perSecond = draws.count { nowMs - it < LOOK_BACK_MS } * SECOND_MS / LOOK_BACK_MS
        return when {
            perSecond <= if (need == Need.FEW) 14 else 11 -> Need.FEW
            perSecond <= 22 -> Need.SOME
            else -> Need.USUAL
        }
    }

    private fun change(to: Need, nowMs: Long) {
        need = to
        sinceMs = nowMs
        judgedMs = nowMs
        run = 0
        draws.clear()
    }

    private companion object {
        const val SECOND_MS = 1000L
        const val LOOK_BACK_MS = 3 * SECOND_MS
    }
}
