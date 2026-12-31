package me.phie.tawc.ui

import kotlin.math.pow
import kotlin.math.roundToInt

/** Colors from colors, without Android so that tests can check them. */
object Mix {
    /** [a] with [share] of [b] in it; opaque. */
    fun of(a: Int, b: Int, share: Float): Int {
        fun part(shift: Int): Int {
            val x = a ushr shift and 0xff
            val y = b ushr shift and 0xff
            return (x + (y - x) * share).roundToInt().coerceIn(0, 255) shl shift
        }
        return (0xff shl 24) or part(16) or part(8) or part(0)
    }

    /** [color] with [alpha] (0 to 1). */
    fun alpha(color: Int, alpha: Float): Int = (color and 0xffffff) or ((alpha * 255).roundToInt().coerceIn(0, 255) shl 24)

    /** WCAG's contrast of two opaque colors, 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val x = luminance(a)
        val y = luminance(b)
        return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun part(shift: Int): Double {
            val v = (color ushr shift and 0xff) / 255.0
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * part(16) + 0.7152 * part(8) + 0.0722 * part(0)
    }
}
