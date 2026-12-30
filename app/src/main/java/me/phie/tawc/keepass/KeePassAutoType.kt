package me.phie.tawc.keepass

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.KeysStore
import me.phie.tawc.shortcuts.TypeTarget
import me.phie.tawc.shortcuts.Typing

/**
 * KeePassXC's shortcut for global Auto-Type was pressed in another window
 * (notes/keepassxc.md "Auto-Type"). Before KeePassXC hears of it, it is
 * started if need be, and its databases are opened with what TAWC has for
 * them. Then its popup asks for the entry, and types it. Main thread.
 */
internal object KeePassAutoType {
    private const val TAG = "tawc"
    /** The user types a password or picks a database meanwhile. */
    private const val READY_MS = 120_000L
    private const val POLL_MS = 150L
    private const val BACK_MS = 5_000L
    /** KeePassXC ignores the shortcut until it knows that it lost the keyboard. */
    private const val LEAVE_MS = 400L

    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    /** By distro: a new press replaces what the last one is waiting for. */
    private val jobs = HashMap<String, Job>()

    fun start(context: Context, target: TypeTarget, program: String, shortcutId: String, soft: Boolean) = run(target.installId) {
        val id = target.installId
        val (inst, entry) = withContext(Dispatchers.IO) { find(context, id) }
        if (inst == null) return@run
        val running = GlobalShortcuts.running(id, program)
        if (running == null) {
            if (entry == null) return@run gone(context, id, program)
            // Also asks for the lock and the databases, as its tile does.
            EntryLauncher.launch(context, inst, entry)
            val live = awaitReady(target, program) ?: return@run
            if (!withContext(Dispatchers.IO) { Typing.settle(context, target) }) return@run
            delay(LEAVE_MS)
            GlobalShortcuts.activate(live, shortcutId, soft)
            return@run
        }
        val tile = entry?.let { DistroLock.Tile(it.id, it.name.ifEmpty { it.id }, databases = true) }
        DistroLock.runWhenUnlocked(target.activity ?: context, inst, tile) {
            run(id) {
                if (!openSaved(context, target)) return@run
                if (!withContext(Dispatchers.IO) { Typing.settle(context, target) }) return@run
                GlobalShortcuts.activate(GlobalShortcuts.running(id, program) ?: return@run, shortcutId, soft)
            }
        }
    }

    private fun run(installId: String, what: suspend () -> Unit) {
        jobs[installId]?.cancel()
        jobs[installId] = main.launch {
            runCatching { what() }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "keepassxc: shortcut failed", it)
            }
        }
    }

    private fun find(context: Context, installId: String): Pair<Installation?, LauncherEntry?> {
        val inst = InstallationStore(context).load(installId)?.takeIf { it.state == Installation.State.READY } ?: return null to null
        return inst to LauncherEntry.list(context, inst).firstOrNull { KeePassXc.runs(it.exec) }
    }

    /** It was uninstalled: the keys are the windows' again. */
    private suspend fun gone(context: Context, installId: String, program: String) {
        withContext(Dispatchers.IO) { KeysStore.of(context, installId).update(program) { it.copy(shortcuts = emptyList(), types = false) } }
        Toast.makeText(context, R.string.shortcut_program_gone, Toast.LENGTH_LONG).show()
    }

    /** Opens the database it shows, and the others, if TAWC has their passwords. False: the user changed their mind. */
    private suspend fun openSaved(context: Context, target: TypeTarget): Boolean {
        val id = target.installId
        val held = KeePassUnlock.take(id)
        val opened = if (held != null) held.opened else {
            val activity = target.activity
            if (activity == null || !withContext(Dispatchers.IO) { KeePassUnlock.opensLocked(context, id) }) return true
            val answer = CompletableDeferred<KeePassUnlock.Answer>()
            KeePassUnlock.ask(activity, id, context.getString(R.string.keepass_prompt_title), R.string.keepass_type) { answer.complete(it) }
            when (val a = answer.await()) {
                is KeePassUnlock.Answer.Open -> a.opened
                // KeePassXC asks for the password itself.
                is KeePassUnlock.Answer.Other -> null
                KeePassUnlock.Answer.Cancelled -> return false
            }
        } ?: return true
        KeePassUnlock.open(context, opened)
        KeePassUnlock.awaitOpened(id)
        return true
    }

    /** It runs, and shows an open database; null if the user went on to something else, or doesn't open one. */
    private suspend fun awaitReady(target: TypeTarget, program: String): GlobalShortcuts.Live? {
        val id = target.installId
        val until = SystemClock.elapsedRealtime() + READY_MS
        var backAt = 0L
        while (SystemClock.elapsedRealtime() < until) {
            delay(POLL_MS)
            if (!target.isOpen) return null
            // Back in the window: the lock was refused, or KeePassXC left alone.
            if (!target.isFocused) backAt = 0L
            else if (backAt == 0L) backAt = SystemClock.elapsedRealtime()
            else if (SystemClock.elapsedRealtime() - backAt > BACK_MS) return null
            // Without a name: the splash of its start.
            val front = NativeBridge.openWindows().firstOrNull { it.focused && it.appId.isNotEmpty() }
            val inIt = front != null && KeePassXc.isWindow(front) && front.installId == id
            if (front != null && !inIt && !target.isFocused) return null
            val live = GlobalShortcuts.running(id, program) ?: continue
            if (inIt && KeePassXc.shows(front!!.title) == KeePassXc.Shows.OTHER && !KeePassUnlock.isOpening(id)) return live
        }
        return null
    }
}
