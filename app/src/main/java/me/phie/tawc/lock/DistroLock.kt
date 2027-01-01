package me.phie.tawc.lock

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.keepass.KeePassStore
import me.phie.tawc.keepass.KeePassUnlock
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.RunningApp
import me.phie.tawc.syncthing.SyncthingPage
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalWindows
import java.util.concurrent.ConcurrentHashMap

/**
 * The distro lock (notes/distro-lock.md): a locked distro
 * ([Installation.locked]) asks for the fingerprint or Android's screen
 * lock before its home opens in TAWC or one of its programs starts,
 * unless something of it already runs.
 *
 * Unlocking lasts while TAWC stays in the foreground ([grants]); once it
 * leaves, only a running program keeps a distro open. A device without a
 * screen lock asks for TAWC's own [LockPassword] instead.
 *
 * A tile can have a lock of its own ([Tile]), with the distro open or not:
 * it asks unless that tile is unlocked or something of it is up, or, if
 * the user wants that, each time its window comes back ([LockCover]).
 *
 * UI entry points wrap their start in [runWhenUnlocked], as with
 * [me.phie.tawc.zerotier.ZtGate]; the home screen shows its own locked
 * pane ([me.phie.tawc.pages.AppsPage]).
 */
object DistroLock {
    private const val TAG = "tawc"
    /** No distro id has one. */
    private const val ANSWER = "answer "

    /** A tile, which may have a lock of its own ([me.phie.tawc.launcher.EntryFields.locked]). */
    class Tile(
        val id: String,
        val name: String,
        /** It starts KeePassXC, whose saved passwords one answer opens too ([KeePassUnlock]). */
        val databases: Boolean = false,
    )

    /** When a locked tile asks. */
    enum class TileLock {
        /** Unless something of it is up. */
        AT_START,
        /** Also when its window comes back on the screen. */
        EACH_TIME,
    }

    /** Distro ids, and tiles by [keyOf]. */
    private val grants = ConcurrentHashMap.newKeySet<String>()
    private val pending = HashMap<Int, () -> Unit>()
    private var nextToken = 1

    /** Android has a screen lock to ask for. */
    fun hasScreenLock(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /** The lock of the tile [tileId] of [installId]; null: it doesn't ask. Reads a file. */
    fun tileLock(context: Context, installId: String, tileId: String): TileLock? {
        val fields = LauncherStore(context).fields(installId, tileId)?.takeIf { it.locked == true } ?: return null
        return if (fields.lockAgain == true) TileLock.EACH_TIME else TileLock.AT_START
    }

    /** Unlocked until TAWC leaves the foreground. */
    fun grant(id: String) {
        grants += id
    }

    /** The user just said who they are for [installId] or a tile of it: that counts for its remote folders too. */
    fun noteAnswer(installId: String) {
        grants += ANSWER + installId
    }

    fun answered(installId: String): Boolean = ANSWER + installId in grants

    fun grantTile(installId: String, tileId: String) {
        grants += keyOf(installId, tileId)
    }

    fun isUnlocked(key: String): Boolean = key in grants

    /** The last window of a tile that asks each time left the screen. */
    fun revokeTile(key: String) {
        grants -= key
    }

    /** Syncthing's page can be in another distro than its tile. */
    fun keyOf(installId: String, tileId: String): String {
        val owner = SyncthingPage.installOf(installId, tileId) ?: return "$installId/$tileId"
        return "$owner/${LauncherEntry.Builtin.SYNCTHING.id}"
    }

    fun revokeAll() {
        grants.clear()
        KeePassUnlock.forget()
    }

    /**
     * Unlocked, or a terminal, window or launch of it is up: what TAWC
     * itself started. Cheap; main thread.
     */
    fun isOpenNow(id: String): Boolean =
        id in grants ||
            TerminalSessions.list(id).isNotEmpty() ||
            NativeBridge.openWindows().any { it.installId == id } ||
            LaunchRegistry.all().any { it.installId == id && RunningApp.isLive(it.state.value) }

    /** The tile may open without asking right now. A terminal window whose
     *  program or connection ended doesn't keep it open. */
    fun allowsTile(context: Context, installId: String, tileId: String): Boolean =
        isUnlocked(keyOf(installId, tileId)) || when (tileLock(context, installId, tileId)) {
            null -> true
            TileLock.AT_START -> isTileUp(installId, tileId)
            // Unlocked for as long as a window of it is on the screen.
            TileLock.EACH_TIME -> false
        }

    private fun isTileUp(installId: String, tileId: String): Boolean =
        TerminalWindows.of(installId, tileId).any { it.session?.isRunning == true } ||
            EntryLauncher.hasWindow(installId, tileId) ||
            SyncthingPage.installOf(installId, tileId)?.let(SyncthingPage::isOpen) == true

    /** Whether [inst], and in it [tile], may open without asking right now (see [isOpenNow]). */
    fun allows(context: Context, inst: Installation, tile: Tile? = null): Boolean =
        (!inst.locked || isOpenNow(inst.id)) &&
            (tile == null || allowsTile(context, inst.id, tile.id))

    /**
     * Any program of [inst] runs, also ones started from a shell that
     * is gone: a process scan, TAWC's own helpers left out. Blocking.
     */
    fun hasPrograms(context: Context, inst: Installation): Boolean = try {
        inst.id in ProcessScanner.busyInstalls(context, listOf(inst))
    } catch (t: Throwable) {
        Log.w(TAG, "lock: process scan failed", t)
        false
    }

    /**
     * Runs [action] now when [inst], and in it [tile], may open
     * ([allows]); otherwise opens [UnlockActivity], which runs it once a
     * running program or the user unlocks it, and drops it if they don't.
     * Both locks take one answer. Main thread.
     */
    fun runWhenUnlocked(context: Context, inst: Installation, tile: Tile? = null, action: () -> Unit) {
        if (allows(context, inst, tile)) {
            action()
            return
        }
        val token = nextToken++
        pending[token] = action
        val intent = UnlockActivity.intent(context, inst.id, tile, token)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        me.phie.tawc.Screens.start(context, intent)
    }

    /** The action waiting on [token], once. */
    internal fun take(token: Int): (() -> Unit)? = pending.remove(token)

    /**
     * Asks over [activity] for what opens locks on this device. [onResult]
     * runs once, on the main thread; false for a cancel or an error. With
     * [databasesOf], a distro, the answer also opens KeePassXC's saved
     * passwords there, for its next window. [typed] gets the lock password
     * if that was it.
     */
    fun authenticate(
        activity: Activity,
        title: CharSequence,
        databasesOf: String? = null,
        typed: (String) -> Unit = {},
        onResult: (Boolean) -> Unit,
    ) {
        if (databasesOf != null && KeePassStore.of(activity, databasesOf).load()?.isUsable == true) {
            // Without them, or with the PIN, which doesn't open them.
            fun without(ok: Boolean) {
                if (ok) KeePassUnlock.hold(KeePassUnlock.Held(databasesOf, null))
                onResult(ok)
            }
            KeePassUnlock.ask(activity, databasesOf, title, R.string.keepass_other_way) { answer ->
                when (answer) {
                    is KeePassUnlock.Answer.Open -> {
                        KeePassUnlock.hold(KeePassUnlock.Held(databasesOf, answer.opened))
                        onResult(true)
                    }
                    is KeePassUnlock.Answer.Other -> if (answer.unlocked) without(true) else authenticate(activity, title, null, typed, ::without)
                    KeePassUnlock.Answer.Cancelled -> onResult(false)
                }
            }
            return
        }
        val password = LockPassword(activity)
        val done = { text: String? ->
            text?.let(typed)
            onResult(text != null)
        }
        if (hasScreenLock(activity)) {
            // Set up since then: whoever did it may not be the one who locked something.
            if (password.usedHere) LockPasswordDialog.askText(activity, title, done) else androidsPrompt(activity, title, onResult)
            return
        }
        if (password.isSet) {
            password.setUsedHere(true)
            LockPasswordDialog.askText(activity, title, done)
        } else {
            // Locked on another device, or here while there was a screen lock.
            LockPasswordDialog.choose(activity, done = done)
        }
    }

    /** Before something is locked: a device without a screen lock needs a password for it. [ready] as in [authenticate]. */
    fun prepare(activity: Activity, ready: (Boolean) -> Unit) {
        if (hasScreenLock(activity) || LockPassword(activity).isSet) ready(true) else LockPasswordDialog.choose(activity) { ready(it != null) }
    }

    /**
     * Android's prompt: a strong biometric (fingerprint), or the PIN,
     * pattern or password.
     */
    private fun androidsPrompt(activity: Activity, title: CharSequence, onResult: (Boolean) -> Unit) {
        var done = false
        fun finish(ok: Boolean) {
            if (done) return
            done = true
            onResult(ok)
        }
        try {
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(activity.getString(R.string.lock_prompt_subtitle))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }
            builder.build().authenticate(
                CancellationSignal(),
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(true)
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(false)
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "lock: prompt failed", t)
            finish(false)
        }
    }

    /**
     * Revokes every grant when the last of TAWC's screens stops (home
     * button, another app, screen off), but not for a rotation, which
     * starts the next one right after.
     */
    val foregroundTracker = ForegroundTracker()

    class ForegroundTracker internal constructor() : Application.ActivityLifecycleCallbacks {
        @Volatile private var started = 0

        /** One of TAWC's screens or windows is on the display. Any thread. */
        val isInFront: Boolean get() = started > 0

        override fun onActivityStarted(activity: Activity) {
            started++
        }

        override fun onActivityStopped(activity: Activity) {
            started = (started - 1).coerceAtLeast(0)
            if (started == 0 && !activity.isChangingConfigurations) revokeAll()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
