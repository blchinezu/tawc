package me.phie.tawc.keepass

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.battery.AppPower
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.lock.LockPasswordDialog
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.SessionBus
import javax.crypto.Cipher

/**
 * Opens KeePassXC's databases with the passwords saved for them
 * (notes/keepassxc.md): asks for the fingerprint, or TAWC's lock password
 * where there is none, and hands them to KeePassXC over the session bus.
 */
internal object KeePassUnlock {
    private const val TAG = "tawc"
    /** An answer given before KeePassXC's window was there. */
    private const val HOLD_MS = 60_000L
    /** KeePassXC may still be starting, with its distro. */
    private const val START_MS = 30_000L
    private const val WINDOW_MS = 5_000L
    /** Making the key from a password takes long on purpose. */
    private const val OPEN_MS = 90_000L
    private const val TITLE_MS = 2_000L
    private const val POLL_MS = 100L

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    class Opened(val installId: String, val vault: KeePassVault, val key: ByteArray)

    sealed interface Answer {
        class Open(val opened: Opened) : Answer
        /** The other button, or nothing (more) to open; [unlocked]: the right lock password was given all the same. */
        class Other(val unlocked: Boolean) : Answer
        data object Cancelled : Answer
    }

    // --- Asking ---

    /**
     * Asks over [activity] for what opens [installId]'s saved passwords.
     * [other] is on the button for doing without. [done] runs once, on the
     * main thread, as this does.
     */
    fun ask(activity: Activity, installId: String, title: CharSequence, other: Int, done: (Answer) -> Unit) {
        val store = KeePassStore.of(activity, installId)
        val vault = store.load() ?: return done(Answer.Other(unlocked = false))
        when (val lock = vault.lock) {
            is KeePassVault.Lock.Fingerprint -> main.launch {
                val cipher = withContext(Dispatchers.IO) { runCatching { FingerprintKey.cipher(lock) } }.getOrElse { e ->
                    Log.w(TAG, "keepassxc: no key: ${e.javaClass.simpleName}")
                    if (e is FingerprintKey.Gone) lost(activity, store, KeePassStore.Lost.FINGERPRINTS)
                    else Toast.makeText(activity.applicationContext, R.string.keepass_keystore, Toast.LENGTH_LONG).show()
                    return@launch done(Answer.Other(unlocked = false))
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch done(Answer.Cancelled)
                prompt(activity, title, vault, cipher, other) { answer ->
                    if (answer != null) return@prompt done(answer)
                    val key = runCatching { FingerprintKey.open(lock, cipher) }
                        .onFailure { Log.w(TAG, "keepassxc: key refused: ${it.javaClass.simpleName}") }.getOrNull()
                    done(if (key == null) Answer.Other(unlocked = false) else Answer.Open(Opened(installId, vault, key)))
                }
            }
            is KeePassVault.Lock.Password -> LockPasswordDialog.askText(activity, title) { text ->
                if (text == null) return@askText done(Answer.Cancelled)
                main.launch {
                    // Too many wrong ones may have come before the right one.
                    val now = store.load()
                    val key = (now?.lock as? KeePassVault.Lock.Password)?.let { withContext(Dispatchers.Default) { store.open(it, text) } }
                    if (now != null && key == null) lost(activity, store, KeePassStore.Lost.PASSWORD)
                    done(if (now == null || key == null) Answer.Other(unlocked = true) else Answer.Open(Opened(installId, now, key)))
                }
            }
        }
    }

    private fun lost(context: Context, store: KeePassStore, why: KeePassStore.Lost) {
        store.drop(why)
        Toast.makeText(context.applicationContext, R.string.keepass_gone, Toast.LENGTH_LONG).show()
    }

    /** Android's prompt for a fingerprint only. [done] gets null for the right one, once. */
    private fun prompt(activity: Activity, title: CharSequence, vault: KeePassVault, cipher: Cipher, other: Int, done: (Answer?) -> Unit) {
        var over = false
        fun finish(answer: Answer?) {
            if (over) return
            over = true
            done(answer)
        }
        try {
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(vault.databases.filter { !it.refused }.joinToString(", ") { it.name })
                .setNegativeButton(activity.getString(other), activity.mainExecutor) { _, _ -> finish(Answer.Other(unlocked = false)) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            }
            builder.build().authenticate(
                BiometricPrompt.CryptoObject(cipher),
                CancellationSignal(),
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(null)

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED) {
                            return finish(Answer.Cancelled)
                        }
                        // Too many tries, or the reader is out of order: Android says which.
                        if (!over) Toast.makeText(activity.applicationContext, errString, Toast.LENGTH_LONG).show()
                        finish(Answer.Other(unlocked = false))
                    }
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "keepassxc: prompt failed", t)
            finish(Answer.Other(unlocked = false))
        }
    }

    // --- An answer that came with the lock's ---

    /** What a lock of the distro or tile was opened with; [opened] null: without the databases. */
    class Held(val installId: String, val opened: Opened?) {
        internal val at = SystemClock.elapsedRealtime()
    }

    private var held: Held? = null

    /** For the window of KeePassXC that comes next, so that it doesn't ask again. Main thread. */
    fun hold(answer: Held) {
        held = answer
    }

    fun take(installId: String): Held? {
        val h = held?.takeIf { it.installId == installId } ?: return null
        held = null
        return h.takeIf { SystemClock.elapsedRealtime() - it.at < HOLD_MS }
    }

    /** TAWC left the foreground. */
    fun forget() {
        held = null
    }

    // --- Handing over ---

    /** By distro, the last one. Main thread. */
    private val opening = HashMap<String, Job>()

    /** Hands KeePassXC what [opened] has, as soon as it is there. Main thread. */
    fun open(context: Context, opened: Opened) {
        val app = context.applicationContext
        opening[opened.installId] = main.launch(Dispatchers.IO) {
            runCatching { hand(app, opened) }.onFailure { Log.w(TAG, "keepassxc: opening failed: ${it.javaClass.simpleName}") }
        }
    }

    fun isOpening(installId: String): Boolean = opening[installId]?.isActive == true

    suspend fun awaitOpened(installId: String) {
        opening[installId]?.join()
    }

    /** It shows a locked database that TAWC has the password of. Reads a file. */
    fun opensLocked(context: Context, installId: String): Boolean {
        val vault = KeePassStore.of(context, installId).load()?.takeIf { it.isUsable } ?: return false
        val locked = titles(installId).mapNotNull(KeePassXc::lockedName)
        return vault.databases.any { !it.refused && it.name in locked }
    }

    private fun hand(app: Context, opened: Opened) {
        val id = opened.installId
        val conn = await(START_MS) { SessionBus.connect(id) } ?: run {
            Log.w(TAG, "keepassxc: no session bus in $id")
            return
        }
        try {
            fun bus(member: String) =
                conn.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, member, "s", listOf(KeePassXc.BUS_NAME))[0]
            if (await(START_MS) { true.takeIf { bus("NameHasOwner") == true } } == null) {
                Log.w(TAG, "keepassxc: it isn't on the session bus of $id")
                return
            }
            val pid = (bus("GetConnectionUnixProcessID") as Long).toInt()
            // Its title says what became of a database.
            await(WINDOW_MS) { titles(id).firstOrNull() }
            val front = titles(id).firstNotNullOfOrNull(KeePassXc::lockedName)
            // Each comes to the front, so the one that is there goes last. One at a
            // time: KeePassXC goes on taking calls while it opens one.
            for (login in opened.vault.logins(opened.key).sortedBy { it.name == front }) {
                AppPower.wake(pid)
                conn.call(
                    KeePassXc.BUS_NAME, KeePassXc.BUS_PATH, KeePassXc.BUS_NAME, "openDatabase", "sss",
                    listOf(login.file, login.password, login.keyFile), OPEN_MS,
                )
                // The call has no result. A file that isn't there now is no reason to forget its password.
                if (!staysLocked(id)) continue
                val refused = when (KeePassCheck.check(app, id, login)) {
                    KeePassCheck.Fit.REFUSED -> true
                    // Only the window can tell.
                    KeePassCheck.Fit.LINES -> titles(id).any { KeePassXc.lockedName(it) == login.name }
                    else -> false
                }
                if (refused) refused(app, opened, login)
            }
        } finally {
            conn.close()
        }
    }

    private fun refused(app: Context, opened: Opened, login: DatabaseLogin) {
        KeePassStore.of(app, opened.installId).update { it.refused(login, opened.key) }
        main.launch { Toast.makeText(app, app.getString(R.string.keepass_refused_toast, login.name), Toast.LENGTH_LONG).show() }
    }

    private fun titles(installId: String): List<String> = NativeBridge.openWindows()
        .filter { KeePassXc.isWindow(it) && (it.installId == installId || it.installId.isEmpty()) && it.title.isNotEmpty() }.map { it.title }

    /** The new title takes a moment. */
    private fun staysLocked(installId: String): Boolean =
        await(TITLE_MS) { true.takeIf { titles(installId).none { KeePassXc.shows(it) == KeePassXc.Shows.LOCKED } } } == null

    private fun <T : Any> await(ms: Long, what: () -> T?): T? {
        val until = SystemClock.elapsedRealtime() + ms
        while (true) {
            what()?.let { return it }
            if (SystemClock.elapsedRealtime() >= until) return null
            Thread.sleep(POLL_MS)
        }
    }
}
