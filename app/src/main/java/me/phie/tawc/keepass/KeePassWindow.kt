package me.phie.tawc.keepass

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import me.phie.tawc.R
import me.phie.tawc.compositor.OpenWindow

/**
 * Asks for the saved databases of a window of KeePassXC when it starts and
 * when it comes back locked ([AskOnce]). Idle for windows of other programs.
 * Made after the window's [me.phie.tawc.lock.LockCover]; main thread.
 */
internal class KeePassWindow(
    private val activity: Activity,
    private val windowId: String,
    /** The lock's cover is over it, and asks first. */
    private val isCovered: () -> Boolean,
) : Application.ActivityLifecycleCallbacks {
    private val asks = windows.getOrPut(windowId) { AskOnce(SystemClock::elapsedRealtime) }
    private var installId = ""
    private var locked: String? = null
    private var starts = false
    private var resumed = false
    private var asking = false

    init {
        activity.registerActivityLifecycleCallbacks(this)
    }

    /** This is the splash of its start in [installId]. */
    fun starts(installId: String) {
        this.installId = installId
        starts = true
        asks.starts()
    }

    fun follow(installId: String, window: OpenWindow) {
        if (!KeePassXc.isWindow(window)) return
        this.installId = installId
        locked = KeePassXc.lockedName(window.title)
        asks.title(KeePassXc.shows(window.title))
        check()
    }

    /**
     * The distro, if passwords are saved: its lock takes one answer for both,
     * also while its databases are open. One may be about to lock ([AskOnce]).
     */
    val savedIn: String? get() = installId.takeIf { it.isNotEmpty() && vault() != null }

    private fun vault() = KeePassStore.of(activity, installId).load()?.takeIf { it.isUsable }

    /** The page of a database without a saved password is the user's own to answer. */
    private fun hasSaved(): Boolean = vault()?.let { v -> starts || v.databases.any { !it.refused && it.name == locked } } == true

    fun check() {
        if (!resumed || asking || installId.isEmpty() || isCovered() || !asks.wants || !hasSaved()) return
        asks.asked()
        KeePassUnlock.take(installId)?.let { held ->
            held.opened?.let { KeePassUnlock.open(activity, it) }
            return
        }
        asking = true
        KeePassUnlock.ask(activity, installId, activity.getString(R.string.keepass_prompt_title), R.string.keepass_type) { answer ->
            asking = false
            if (answer is KeePassUnlock.Answer.Open) KeePassUnlock.open(activity, answer.opened)
        }
    }

    override fun onActivityStarted(activity: Activity) = asks.shown()

    override fun onActivityResumed(activity: Activity) {
        resumed = true
        activity.window.decorView.post(::check)
    }

    override fun onActivityPaused(activity: Activity) {
        resumed = false
    }

    override fun onActivityStopped(activity: Activity) {
        // The next Activity of the window is about to start.
        if (activity.isChangingConfigurations) return
        starts = false
        asks.hidden()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        /** Outlive the Activity, which Android may make anew. */
        private val windows = HashMap<String, AskOnce>()

        /** The window [id] closed. */
        fun forget(id: String) {
            windows -= id
        }
    }
}
