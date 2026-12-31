package me.phie.tawc.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.widget.ImageView
import me.phie.tawc.R
import me.phie.tawc.install.DistroColor
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry

/** How large a distro's badge is, in dp. */
enum class DoorSize(val width: Int, val height: Int) {
    S(26, 30),
    M(42, 50),
    L(60, 72),
}

/** A distro's badge: an arched door in its color, with its first letter or [symbol] on it. */
class DoorDrawable(private val fill: Int, private val on: Int, private val letter: String, private val symbol: Drawable? = null) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val text = Rect()

    override fun onBoundsChange(bounds: Rect) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        path.reset()
        path.addRoundRect(
            RectF(bounds), floatArrayOf(w / 2, h / 2, w / 2, h / 2, w * 0.2f, h * 0.2f, w * 0.2f, h * 0.2f), Path.Direction.CW,
        )
    }

    override fun draw(canvas: Canvas) {
        paint.color = fill
        canvas.drawPath(path, paint)
        val h = bounds.height()
        // The arch takes room from the top.
        val middle = bounds.top + h * 0.54f
        if (symbol != null) {
            val size = (bounds.width() * 0.55f).toInt()
            val left = bounds.centerX() - size / 2
            val top = (middle - size / 2).toInt()
            symbol.setBounds(left, top, left + size, top + size)
            symbol.setTint(on)
            symbol.draw(canvas)
            return
        }
        paint.color = on
        paint.textSize = h * 0.46f
        paint.typeface = weight(700)
        paint.textAlign = Paint.Align.CENTER
        paint.getTextBounds(letter, 0, letter.length, text)
        canvas.drawText(letter, bounds.exactCenterX(), middle - text.exactCenterY(), paint)
    }

    /** In the middle of a square of [size] px, for a notification. */
    fun toSquare(size: Int): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
        val width = size * DoorSize.L.width / DoorSize.L.height
        setBounds((size - width) / 2, 0, (size + width) / 2, size)
        draw(Canvas(it))
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** The first letter or number of a name. */
        fun letterOf(name: String): String {
            val at = name.indices.firstOrNull { !Character.isLowSurrogate(name[it]) && Character.isLetterOrDigit(name.codePointAt(it)) } ?: return "?"
            return String(Character.toChars(name.codePointAt(at))).uppercase()
        }
    }
}

/** A distro's color in the look of this screen. */
fun Context.tones(color: DistroColor): DistroColor.Tones = look.let { color.tones(it.dark, it.black) }

fun Context.tones(inst: Installation): DistroColor.Tones = tones(DistroColor.of(inst))

fun Context.door(inst: Installation, locked: Boolean = false): Drawable =
    door(DistroColor.of(inst), DistroRegistry.displayLabel(inst), locked)

fun Context.door(color: DistroColor, name: String, locked: Boolean = false): Drawable =
    DoorDrawable(tones(color).main, look.bg, DoorDrawable.letterOf(name), if (locked) symbol(R.drawable.sym_lock) else null)

/** [door] as a view of [size]. */
fun Context.doorView(inst: Installation, size: DoorSize = DoorSize.S, locked: Boolean = false): ImageView =
    doorView(door(inst, locked), size)

fun Context.doorView(door: Drawable, size: DoorSize): ImageView = object : ImageView(this) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(dp(size.width), dp(size.height))
}.apply {
    setImageDrawable(door)
    scaleType = ImageView.ScaleType.FIT_XY
    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
}
