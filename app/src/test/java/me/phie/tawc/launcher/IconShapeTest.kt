package me.phie.tawc.launcher

import me.phie.tawc.launcher.IconShape.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [IconShape.squareIn]: which pictures get rounded corners. */
class IconShapeTest {
    private val size = 100

    private fun square(width: Int = size, height: Int = size, alpha: (x: Int, y: Int) -> Int): Box? =
        IconShape.squareIn(width, height, IntArray(width * height) { alpha(it % width, it / width) shl 24 or 0x336699 })

    private fun solid(inside: Boolean) = if (inside) 255 else 0

    @Test
    fun fullPicture() = assertEquals(Box(0, 0, 100, 100), square { _, _ -> 255 })

    @Test
    fun squareWithAMarginAndAShadow() = assertEquals(
        Box(10, 10, 90, 90),
        square { x, y -> if (x in 10..89 && y in 10..89) 255 else if (x in 12..93 && y in 12..93) 60 else 0 },
    )

    @Test
    fun barelyRoundedSquare() = assertEquals(Box(0, 0, 100, 100), square { x, y -> solid(rounded(x, y, 8)) })

    @Test
    fun otherShapesStay() {
        assertNull("nothing", square { _, _ -> 0 })
        assertNull("circle", square { x, y -> solid((x - 50) * (x - 50) + (y - 50) * (y - 50) < 2500) })
        assertNull("letter H", square { x, y -> solid(x < 25 || x >= 75 || y in 40..60) })
        assertNull("sheet with a folded corner", square { x, y -> solid(x - y < 70) })
        assertNull("wide screen", square(100, 60) { _, _ -> 255 })
        assertNull("frame with a gap", square { x, y -> solid(y > 0 || x !in 45..55) })
    }

    private fun rounded(x: Int, y: Int, r: Int): Boolean {
        val dx = maxOf(r - x, x - (size - 1 - r), 0)
        val dy = maxOf(r - y, y - (size - 1 - r), 0)
        return dx * dx + dy * dy <= r * r
    }
}
