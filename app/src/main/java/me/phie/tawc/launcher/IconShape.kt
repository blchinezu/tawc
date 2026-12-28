package me.phie.tawc.launcher

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader

/**
 * Square icons (most websites' ones, some apps') look out of place between
 * the others: they get rounded corners. Decided by the picture alone.
 */
internal object IconShape {
    /** Of the shorter side, about what Android's own icons have. */
    private const val RADIUS = 0.22f

    /** Alpha from which a pixel belongs to the shape; less is a shadow. */
    private const val SOLID = 128

    /** How much of each side, at its ends, may be missing: the picture's own small rounding. */
    private const val ENDS = 0.15f

    /** A longer rectangle is a sheet of paper or a screen, not a tile. */
    private const val SQUARE = 0.8f

    /** [right] and [bottom] are the first pixel outside. */
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Where the picture's square is, or null if what it shows has another shape. */
    fun squareIn(width: Int, height: Int, pixels: IntArray): Box? {
        fun solid(x: Int, y: Int) = pixels[y * width + x] ushr 24 >= SOLID
        val rows = 0 until height
        val columns = 0 until width
        val top = rows.firstOrNull { y -> columns.any { solid(it, y) } } ?: return null
        val bottom = rows.last { y -> columns.any { solid(it, y) } }
        val left = columns.first { x -> rows.any { solid(x, it) } }
        val right = columns.last { x -> rows.any { solid(x, it) } }
        val (w, h) = right - left + 1 to bottom - top + 1
        if (minOf(w, h) < SQUARE * maxOf(w, h)) return null
        val (endX, endY) = (w * ENDS).toInt() to (h * ENDS).toInt()
        val sides = (left + endX..right - endX).all { solid(it, top) && solid(it, bottom) } &&
            (top + endY..bottom - endY).all { solid(left, it) && solid(right, it) }
        return if (sides) Box(left, top, right + 1, bottom + 1) else null
    }

    /**
     * [src] with its square's corners rounded, or [src] itself. A picture
     * smaller than [targetPx] is enlarged, or its corners would be jagged.
     */
    fun round(src: Bitmap, targetPx: Int): Bitmap {
        val pixels = IntArray(src.width * src.height)
        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
        val box = squareIn(src.width, src.height, pixels) ?: return src
        val scale = maxOf(1f, targetPx.toFloat() / minOf(src.width, src.height))
        val out = Bitmap.createBitmap((src.width * scale).toInt(), (src.height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(Matrix().apply { setScale(scale, scale) }) }
        val square = RectF(box.left * scale, box.top * scale, box.right * scale, box.bottom * scale)
        val radius = minOf(square.width(), square.height()) * RADIUS
        Canvas(out).drawRoundRect(square, radius, radius, paint)
        return out
    }
}
