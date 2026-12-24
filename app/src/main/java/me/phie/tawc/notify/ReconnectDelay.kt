package me.phie.tawc.notify

/**
 * How long to wait before connecting again to a session bus that dropped
 * TAWC ([SessionBus]): at once the first time, then longer and longer, and
 * from the start again once a connection has held for [SETTLED_MS].
 */
internal class ReconnectDelay {
    private var tries = 0
    private var connectedAt: Long? = null

    fun connected(nowMs: Long) {
        connectedAt = nowMs
    }

    /** The connection went, or an attempt failed: ms until the next one. */
    fun next(nowMs: Long): Long {
        if (connectedAt?.let { nowMs - it >= SETTLED_MS } == true) tries = 0
        connectedAt = null
        return DELAYS_MS[tries.coerceAtMost(DELAYS_MS.lastIndex)].also { tries++ }
    }

    companion object {
        const val SETTLED_MS = 60_000L
        internal val DELAYS_MS = longArrayOf(0, 1_000, 5_000, 30_000, 5 * 60_000)
    }
}
