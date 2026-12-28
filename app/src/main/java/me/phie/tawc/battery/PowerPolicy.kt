package me.phie.tawc.battery

/** How an app runs right now, from lightest to strictest. */
enum class Level {
    NORMAL,
    /** Slow cores, low priority. */
    SLOW,
    /** [SLOW], and only [PowerPolicy.SLICE_RUN_MS] of every [PowerPolicy.SLICE_MS]. */
    SLICED,
    PAUSED,
    CLOSED,
}

/**
 * Decides an app's [Level] from its rules and what is going on
 * (notes/battery.md). Pure; [AppPower] gathers the facts and acts. Times are
 * elapsed real time, which goes on while the device sleeps.
 */
object PowerPolicy {
    /** From leaving the app to its background mode. */
    const val SETTLE_MS = 10_000L
    /** The same after a call, sound or a share: a pause between two songs
     *  isn't the end of the music. */
    const val AFTER_USE_MS = 60_000L
    const val SLICE_MS = 3_000L
    const val SLICE_RUN_MS = 300L

    data class State(
        /** Android shows one of its windows. */
        val visible: Boolean,
        /** A call, sound, screen share, download or install is running. */
        val inUse: Boolean,
        /** Since when nobody needs it. */
        val idleSince: Long,
        /** [SETTLE_MS] or [AFTER_USE_MS]. */
        val settleMs: Long = SETTLE_MS,
        /** Other apps play or record through it (Easy Effects). */
        val soundDevice: Boolean = false,
        /** It was asked to close and stayed. */
        val refusedClose: Boolean = false,
    )

    /** [recheckAt]: when time alone changes the answer, if it does. */
    data class Decision(val level: Level, val recheckAt: Long? = null)

    fun decide(rules: BatteryRules, charging: Boolean, state: State, now: Long): Decision {
        if (rules.onlyOnBattery && charging) return Decision(Level.NORMAL)
        val front = if (rules.foreground == PowerMode.THROTTLED) Level.SLOW else Level.NORMAL
        if (state.visible || state.inUse) return Decision(front)
        val settled = state.idleSince + state.settleMs
        if (now < settled) return Decision(front, settled)
        val after = state.idleSince + rules.afterMinutes * 60_000L
        val decision = when {
            rules.after == rules.background -> Decision(level(rules.background))
            // Whatever the minutes say, the background mode comes first.
            now < maxOf(after, settled) -> Decision(level(rules.background), after)
            rules.after == PowerMode.CLOSE && state.refusedClose -> Decision(Level.PAUSED)
            else -> Decision(level(rules.after))
        }
        // Paused, it would stop every other app's sound.
        if (state.soundDevice && decision.level > Level.SLOW) return Decision(Level.SLOW)
        return decision
    }

    /**
     * Whether an app that was hidden from [since] until [now] was due to be
     * paused. It stood still then even if nobody paused it: while the device
     * sleeps, or Android freezes TAWC with all its programs, no timer runs.
     */
    fun wasDue(
        rules: BatteryRules,
        charging: Boolean,
        since: Long,
        lastUse: Long,
        unpluggedAt: Long,
        inUse: Boolean,
        soundDevice: Boolean,
        now: Long,
    ): Boolean {
        val idleSince = maxOf(since, lastUse, if (rules.onlyOnBattery) unpluggedAt else 0L)
        val settle = if (idleSince == lastUse) AFTER_USE_MS else SETTLE_MS
        val state = State(visible = false, inUse, idleSince, settle, soundDevice)
        return decide(rules, charging, state, now).level >= Level.PAUSED
    }

    /** For a sound device that other apps used: it goes at [goesAt], soon after
     *  the last of them, and not earlier because it was hidden for long. */
    fun afterCompany(decision: Decision, state: State, goesAt: Long, now: Long): Decision = when {
        state.visible || state.inUse || state.refusedClose -> decision
        now >= goesAt -> Decision(Level.CLOSED)
        else -> Decision(minOf(decision.level, Level.PAUSED), minOf(goesAt, decision.recheckAt ?: goesAt))
    }

    private fun level(mode: PowerMode) = when (mode) {
        PowerMode.NORMAL -> Level.NORMAL
        PowerMode.THROTTLED -> Level.SLICED
        PowerMode.PAUSE -> Level.PAUSED
        PowerMode.CLOSE -> Level.CLOSED
    }
}
