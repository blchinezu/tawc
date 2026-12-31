package me.phie.tawc.launcher

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import me.phie.tawc.R
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look

/** The apps' icons in every place that shows them, each decoded once per size. */
object AppIcons {
    /** Edge in dp: in a line of a list, of a tile, on an app's page. */
    const val SMALL = 40
    const val TILE = 56
    const val LARGE = 68

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val loaders = java.util.concurrent.ConcurrentHashMap<Int, IconLoader>()

    fun dropStale() = loaders.values.forEach { it.dropStale() }

    internal fun load(path: String, view: ImageView, size: Int, terminal: Boolean) =
        loaders.getOrPut(size) { IconLoader(scope, size) }
            .load(path, view, if (terminal) R.drawable.ic_terminal_fallback else R.drawable.ic_app_fallback)
}

/** An app's own icon, [size] dp wide, with a green dot while it is open. */
class AppIcon(context: Context, private val size: Int) : FrameLayout(context) {
    private val picture = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private var dot: View? = null

    init {
        addView(picture, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = MeasureSpec.makeMeasureSpec(dp(size), MeasureSpec.EXACTLY)
        super.onMeasure(s, s)
    }

    fun show(entry: LauncherEntry): AppIcon = show(entry.iconPath, entry.terminal, entry.builtin)

    fun show(path: String, terminal: Boolean = false, builtin: LauncherEntry.Builtin? = null): AppIcon {
        picture.background = null
        picture.imageTintList = null
        picture.setPadding(0, 0, 0, 0)
        if (builtin == null || path.isNotEmpty()) {
            AppIcons.load(path, picture, dp(size), terminal)
            return this
        }
        picture.tag = null
        picture.setImageResource(builtin.iconRes)
        if (builtin.fullColorIcon) return this
        if (builtin.opensTerminal) {
            // White on a round black tile, like a terminal entry.
            picture.setBackgroundResource(R.drawable.builtin_icon_bg)
            picture.imageTintList = ColorStateList.valueOf(Color.WHITE)
            inset(dp(size) / 4)
        } else {
            picture.imageTintList = ColorStateList.valueOf(look.muted)
            inset(dp(size) / 8)
        }
        return this
    }

    private fun inset(by: Int) = picture.setPadding(by, by, by, by)

    var open = false
        set(value) {
            if (field == value) return
            field = value
            dot?.let(::removeView)
            dot = if (!value) null else View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(look.ok)
                    setStroke(dp(3), look.bg)
                }
            }.also { addView(it, LayoutParams(dp(16), dp(16), android.view.Gravity.BOTTOM or android.view.Gravity.END).also { p -> p.setMargins(0, 0, -dp(3), -dp(3)) }) }
        }
}
