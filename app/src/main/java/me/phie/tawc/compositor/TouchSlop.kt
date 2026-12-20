package me.phie.tawc.compositor

import kotlin.math.hypot

/**
 * Holds back a finger's moves until it leaves [slopPx] (Android's touch
 * slop) of where it went down, so a tap reaches Linux apps as a down and
 * an up. Android leaves that slop to each app, and GTK 3 has none where
 * it counts: its file list starts a rubber band on the first move however
 * small, a file drag past 8 px, its scrolled windows keep the touch as a
 * scroll, and each of those loses the click (notes/input.md "Touch slop").
 */
internal class TouchSlop(private val slopPx: Float) {
    /** Fingers still inside the slop: where they went down. */
    private val inside = HashMap<Int, Pair<Float, Float>>()

    fun down(id: Int, x: Float, y: Float) {
        inside[id] = x to y
    }

    /** True: send this move. Once a finger is out it stays out. */
    fun moved(id: Int, x: Float, y: Float): Boolean {
        val (x0, y0) = inside[id] ?: return true
        if (hypot(x - x0, y - y0) <= slopPx) return false
        inside.remove(id)
        return true
    }

    fun up(id: Int) {
        inside.remove(id)
    }

    fun clear() {
        inside.clear()
    }
}
