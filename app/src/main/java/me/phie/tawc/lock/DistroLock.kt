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
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.launcher.RunningApp
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.TerminalSessions
import java.util.concurrent.ConcurrentHashMap

/**
 * The distro lock (notes/distro-lock.md): a locked distro
 * ([Installation.locked]) asks for the fingerprint or Android's screen
 * lock before its home opens in TAWC or one of its programs starts,
 * unless something of it already runs.
 *
 * Unlocking lasts while TAWC stays in the foreground ([grants]); once it
 * leaves, only a running program keeps a distro open. Without a screen
 * lock on the phone nothing can be asked, so a locked distro opens
 * freely; removing the screen lock takes the credential anyway.
 *
 * UI entry points wrap their start in [runWhenUnlocked], as with
 * [me.phie.tawc.zerotier.ZtGate]; the home screen shows its own locked
 * pane (MainActivity).
 */
object DistroLock {
    private const val TAG = "tawc"

    private val grants = ConcurrentHashMap.newKeySet<String>()
    private val pending = HashMap<Int, () -> Unit>()
    private var nextToken = 1

    /** Android has a screen lock to ask for. */
    fun available(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /** [inst] asks before it opens. */
    fun guards(context: Context, inst: Installation): Boolean = inst.locked && available(context)

    /** Unlocked until TAWC leaves the foreground. */
    fun grant(id: String) {
        grants += id
    }

    fun revokeAll() = grants.clear()

    /**
     * Unlocked, or a terminal, window or launch of it is up: what TAWC
     * itself started. Cheap; main thread.
     */
    fun isOpenNow(id: String): Boolean =
        id in grants ||
            TerminalSessions.list(id).isNotEmpty() ||
            NativeBridge.openWindows().any { it.installId == id } ||
            LaunchRegistry.all().any { it.installId == id && RunningApp.isLive(it.state.value) }

    /** Whether [inst] may open without asking right now (see [isOpenNow]). */
    fun allows(context: Context, inst: Installation): Boolean = !guards(context, inst) || isOpenNow(inst.id)

    /**
     * Any program of [inst] runs, also ones started from a shell that
     * is gone: a process scan, TAWC's own helpers left out. Blocking.
     */
    fun hasPrograms(context: Context, inst: Installation): Boolean = try {
        GuestServices.withoutServices(ProcessScanner.scan(context, listOf(inst)).processes)
            .any { it.ownerInstallId == inst.id }
    } catch (t: Throwable) {
        Log.w(TAG, "lock: process scan failed", t)
        false
    }

    /**
     * Runs [action] now when [inst] may open ([allows]); otherwise opens
     * [UnlockActivity], which runs it once a running program or the
     * user unlocks it, and drops it if they don't. Main thread.
     */
    fun runWhenUnlocked(context: Context, inst: Installation, action: () -> Unit) {
        if (allows(context, inst)) {
            action()
            return
        }
        val token = nextToken++
        pending[token] = action
        val intent = UnlockActivity.intent(context, inst.id, token)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** The action waiting on [token], once. */
    internal fun take(token: Int): (() -> Unit)? = pending.remove(token)

    /**
     * Android's prompt over [activity]: a strong biometric (fingerprint),
     * or the PIN, pattern or password. [onResult] runs once, on the main
     * thread; false for a cancel or an error.
     */
    fun authenticate(activity: Activity, title: CharSequence, onResult: (Boolean) -> Unit) {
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
    val foregroundTracker = object : Application.ActivityLifecycleCallbacks {
        private var started = 0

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
