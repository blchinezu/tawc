package me.phie.tawc.terminal

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import me.phie.tawc.Screens
import me.phie.tawc.battery.AppPower
import java.util.UUID

/**
 * A terminal window: a card of its own in Android's recent apps, shown by a
 * [TerminalActivity]. It outlives that while Android recreates it.
 */
internal class TerminalWindow(
    val id: String,
    val installId: String,
    /** The tile it belongs to: its settings count, and a tap on it brings the window forward. */
    val entryId: String,
    val name: String,
    val iconPath: String,
    /** What it runs; null: a plain shell, or with [ssh] what the tile says. */
    val command: TerminalPane.CommandTab?,
    /** An SSH connection ([SshConnection]). */
    val ssh: Boolean,
) {
    /** Null until it is started, and once it ended. */
    @Volatile var session: TerminalSession? = null

    /** [TerminalLook.keepOpen], for when it ends while no Activity shows it. */
    @Volatile var keepOpen = false

    /** With [keepOpen]: the last [session], which ended, for its output. */
    @Volatile var ended: TerminalSession? = null

    /** The last [session] ended and the window stays. False: it goes. */
    fun keep(): Boolean {
        // A program has waited for a key already.
        if (!keepOpen || command != null) return false
        ended = session ?: return false
        session = null
        return true
    }

    /** For the SSH connection that is up or being made. */
    var passwords: PasswordTyper? = null
    var hop: EntryHop? = null
    var sshs = 1

    /** The [session] installs ssh. */
    var installing = false

    /** Its tile was tapped: an SSH connection that ended is to be made again. */
    var connectAgain = false

    /** The window is on screen. */
    @Volatile var visible = true
    @Volatile var usedAt = SystemClock.elapsedRealtime()

    /** The shell's, or 0. */
    val pid: Int get() = session?.takeIf { it.isRunning }?.pid?.coerceAtLeast(0) ?: 0
}

/**
 * The open terminal windows (notes/terminal.md "Windows"). The process keeps
 * them, not Android: a card left over from an earlier process has none and
 * closes, unless it is an SSH connection's, which can be made again
 * ([restore]). Changes on the main thread; read from any.
 */
internal object TerminalWindows {
    private val open = LinkedHashMap<String, TerminalWindow>()
    private val changes = MutableStateFlow(0)

    /** Counts windows that came, went or changed. */
    val changed: StateFlow<Int> get() = changes

    @Synchronized
    fun get(id: String): TerminalWindow? = open[id]

    /** Of the tile [entryId], last used first. */
    @Synchronized
    fun of(installId: String, entryId: String): List<TerminalWindow> =
        open.values.filter { it.installId == installId && it.entryId == entryId }.sortedByDescending { it.usedAt }

    fun isOpen(installId: String, entryId: String): Boolean = of(installId, entryId).isNotEmpty()

    @Synchronized
    fun all(): List<TerminalWindow> = open.values.toList()

    /** [beside]: in the other half of a split screen ([me.phie.tawc.SplitScreen]). */
    fun open(context: Context, window: TerminalWindow, beside: Boolean = false) {
        synchronized(this) { open[window.id] = window }
        Screens.start(context, intent(context, window), beside)
    }

    /** The window that [intent]'s card was in an earlier process; null when what ran in it is gone for good. */
    fun restore(intent: Intent): TerminalWindow? {
        val window = TerminalWindow(
            id = idOf(intent) ?: return null,
            installId = intent.getStringExtra(EXTRA_INSTALL) ?: return null,
            entryId = intent.getStringExtra(EXTRA_ENTRY) ?: return null,
            name = intent.getStringExtra(EXTRA_NAME).orEmpty(),
            iconPath = intent.getStringExtra(EXTRA_ICON).orEmpty(),
            command = null, ssh = true,
        )
        synchronized(this) { open[window.id] = window }
        return window
    }

    fun newId(): String = UUID.randomUUID().toString()

    /** The last used window of a tile, one on the display in use before others. False if it has none. */
    fun bringForward(context: Context, installId: String, entryId: String, beside: Boolean = false): Boolean {
        toFront(context, of(installId, entryId).sortedByDescending { Screens.isHere(it.id) }.firstOrNull() ?: return false, beside)
        return true
    }

    fun toFront(context: Context, id: String) {
        toFront(context, get(id) ?: return, beside = false)
    }

    private fun toFront(context: Context, window: TerminalWindow, beside: Boolean) {
        // One that ended with its output kept is looked at first.
        window.connectAgain = window.session == null && window.ended == null
        if (!Screens.toFront(context, window.id, uri(window.id), beside) { intent(context, window) }) {
            // Android dropped its card, but what runs in it goes on.
            Screens.start(context, intent(context, window), beside)
        }
    }

    /** Its shell was started, it came on screen or left it. */
    fun changed() {
        changes.update { it + 1 }
        AppPower.terminalsChanged(all())
    }

    /** Closed by the user, or by [AppPower]: ends what runs in it, as a desktop terminal does. */
    fun close(id: String) {
        val window = remove(id) ?: return
        window.session?.let {
            if (it.pid > 0) TerminalSessions.hangUp(listOf(it))
            // Not started yet: there is nothing that could end.
            else TerminalSessions.remove(window.installId, it)
        }
        // After the hangup: if it was paused, it goes on to find that.
        changed()
    }

    /** [close], for a window whose Activity doesn't know yet. Main thread. */
    fun closeCard(context: Context, id: String) {
        close(id)
        card(context, id)?.finishAndRemoveTask()
    }

    /** [closeCard] for all of a distro, or all there are: Exit. Any thread. */
    fun closeAll(context: Context, installId: String? = null) {
        Handler(Looper.getMainLooper()).post {
            for (w in all()) if (installId == null || w.installId == installId) closeCard(context, w.id)
        }
    }

    /** Its program ended and the window goes. */
    fun forget(id: String) {
        if (remove(id) != null) changed()
    }

    /** The same while no Activity shows it. */
    fun ended(session: TerminalSession) {
        val window = all().firstOrNull { it.session === session } ?: return
        if (window.keep()) return changed()
        forget(window.id)
        card(Screens.context ?: return, window.id)?.finishAndRemoveTask()
    }

    @Synchronized
    private fun remove(id: String): TerminalWindow? {
        Screens.windowGone(id)
        return open.remove(id)
    }

    private fun card(context: Context, id: String): ActivityManager.AppTask? = Screens.task(context, uri(id))

    private fun uri(id: String): Uri = Uri.parse("$URI$id")

    /** The window an intent of [intent] is for, or null. */
    fun idOf(intent: Intent?): String? = intent?.dataString?.takeIf { it.startsWith(URI) }?.removePrefix(URI)

    private fun intent(context: Context, window: TerminalWindow): Intent =
        Intent(context, TerminalActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri(window.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            if (!window.ssh) return@apply
            putExtra(EXTRA_INSTALL, window.installId)
            putExtra(EXTRA_ENTRY, window.entryId)
            putExtra(EXTRA_NAME, window.name)
            putExtra(EXTRA_ICON, window.iconPath)
        }

    private const val URI = "tawc://terminal/"
    private const val EXTRA_INSTALL = "install"
    private const val EXTRA_ENTRY = "entry"
    private const val EXTRA_NAME = "name"
    private const val EXTRA_ICON = "icon"
}
