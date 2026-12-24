package me.phie.tawc.terminal

/**
 * Whether the screen is held on for a terminal in which something changes:
 * from a change until [holdMs] after the last one. Then Android's own
 * screen timeout begins. A steady stream of changes switches it only once.
 */
internal class ChangeHold(private val holdMs: Long) {
    private var last = 0L
    var held = false
        private set

    /** Something changed. True if the hold starts with it: ask [left] in [holdMs]. */
    fun changed(nowMs: Long): Boolean {
        last = nowMs
        if (held) return false
        held = true
        return true
    }

    /** Ms to ask again in, or 0: nothing changed for [holdMs] and the hold ends. */
    fun left(nowMs: Long): Long {
        val left = (last + holdMs - nowMs).coerceAtLeast(0)
        if (left == 0L) held = false
        return left
    }
}
