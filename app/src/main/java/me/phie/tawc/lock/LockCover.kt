package me.phie.tawc.lock

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import me.phie.tawc.R
import me.phie.tawc.install.DistroColor
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.ui.DoorDrawable
import me.phie.tawc.ui.DoorSize
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look
import me.phie.tawc.ui.symbol

/**
 * For the window of a tile that asks each time it comes back
 * ([me.phie.tawc.launcher.EntryFields.lockAgain], notes/distro-lock.md
 * "Asking again"): covers it as soon as it is off the screen, so nothing of
 * it shows on the way back, and takes all input until the user unlocks it.
 * What runs in it goes on. Made after `setContentView`; main thread.
 */
internal class LockCover(
    private val activity: Activity,
    private val windowId: String,
    /** There is something to hide. */
    private val hasContent: () -> Boolean = { true },
    /** The distro whose KeePassXC passwords the answer opens too, if this is a window for them. */
    private val databasesOf: () -> String? = { null },
    /** The window can take the focus again. */
    private val lifted: () -> Unit,
) : Application.ActivityLifecycleCallbacks {
    /** The tile whose window this is. */
    class Guard(val installId: String, val tile: DistroLock.Tile) {
        val key: String get() = DistroLock.keyOf(installId, tile.id)
    }

    private var guard: Guard? = windows.waiting[windowId]
    private var cover: View? = null
    private var focusability = 0
    private var started = false
    private var resumed = false
    private var asking = false
    private var refusedAt = -REFUSED_MS

    val isUp: Boolean get() = cover != null

    init {
        activity.registerActivityLifecycleCallbacks(this)
        if (guard != null) raise()
    }

    /** What the window's tile says, now and after an edit; null: it doesn't ask again. */
    fun follow(new: Guard?) {
        val old = guard
        guard = new
        when {
            new == null -> {
                windows.forget(windowId)
                lift()
            }
            started -> windows.shown(windowId, new.key)
            old == null -> close()
        }
    }

    override fun onActivityStarted(activity: Activity) {
        started = true
        val guard = guard ?: return
        windows.shown(windowId, guard.key)
        // Its tile was tapped, which has asked already.
        if (isUp && DistroLock.isUnlocked(guard.key)) lift()
    }

    override fun onActivityResumed(activity: Activity) {
        resumed = true
        cover?.post { if (resumed) ask(byItself = true) }
    }

    override fun onActivityPaused(activity: Activity) {
        resumed = false
    }

    override fun onActivityStopped(activity: Activity) {
        started = false
        // The next Activity of the window is about to start.
        if (guard == null || activity.isChangingConfigurations) return
        windows.hidden(windowId)
        if (!activity.isFinishing) close()
    }

    private fun close() {
        if (!hasContent()) return
        windows.waiting[windowId] = guard ?: return
        raise()
    }

    private fun ask(byItself: Boolean) {
        val guard = guard ?: return
        if (!isUp || asking) return
        if (DistroLock.isUnlocked(guard.key)) return lift()
        // Android's PIN screen left without an answer: not the same question again at once.
        if (byItself && SystemClock.elapsedRealtime() - refusedAt < REFUSED_MS) return
        asking = true
        DistroLock.authenticate(activity, activity.getString(R.string.lock_prompt_title, guard.tile.name), databasesOf()) { ok ->
            asking = false
            if (ok) {
                DistroLock.grantTile(guard.installId, guard.tile.id)
                lift()
            } else {
                refusedAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun content(): ViewGroup = activity.findViewById(android.R.id.content)

    private fun raise() {
        if (cover != null) return
        val content = content()
        // Neither keys nor a keyboard reach what can't have the focus.
        (content.getChildAt(0) as ViewGroup).let {
            focusability = it.descendantFocusability
            it.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val view = build()
        cover = view
        content.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.requestFocus()
        WindowCompat.getInsetsController(activity.window, view).hide(WindowInsetsCompat.Type.ime())
    }

    private fun lift() {
        windows.waiting -= windowId
        val view = cover ?: return
        cover = null
        val content = content()
        content.removeView(view)
        (content.getChildAt(0) as ViewGroup).let {
            it.descendantFocusability = focusability
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        lifted()
    }

    private fun build(): View {
        // Black like the bars around it, whatever TAWC's look.
        val inst = guard?.let { InstallationStore(activity).load(it.installId) }
        val color = (inst?.let(DistroColor::of) ?: DistroColor.SLATE).tones(dark = true, black = true).main
        val door = activity.doorView(DoorDrawable(color, Color.BLACK, "", activity.symbol(R.drawable.sym_lock)), DoorSize.L)
        fun text(value: CharSequence, size: Float, color: Int, weight: Int) = TextView(activity).apply {
            text = value
            look(size, color, weight)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            addView(door)
            addView(text(guard?.tile?.name.orEmpty(), 19f, Color.WHITE, 600), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(text(activity.getString(R.string.lock_cover), 14.5f, 0xFFB6B1A8.toInt(), 400), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { ask(byItself = false) }
            // A mouse, a pen or something dragged would go on to the window below.
            setOnGenericMotionListener { _, _ -> true }
            setOnHoverListener { _, _ -> true }
            setOnDragListener { _, _ -> true }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        private const val REFUSED_MS = 1000L

        private val windows = TileWindows<Guard>(DistroLock::revokeTile)

        /** The window [id] closed. */
        fun forget(id: String) = windows.forget(id)
    }
}
