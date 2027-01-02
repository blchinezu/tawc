package me.phie.tawc.shortcuts

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import me.phie.tawc.battery.AppPower
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.keepass.KeePassAutoType
import me.phie.tawc.keepass.KeePassXc
import me.phie.tawc.launcher.DesktopEntryFile
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.notify.PortalShortcut
import me.phie.tawc.notify.ShortcutKeeper
import me.phie.tawc.notify.WantedShortcut
import me.phie.tawc.share.ScreenShares
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Key combinations that reach a Linux program while the user is in another
 * window (notes/shortcuts.md). Programs ask for them through
 * [me.phie.tawc.notify.GlobalShortcutsPortal]; the user chooses the keys
 * once. They count only in the windows of the program's own distro, so the
 * same program can have the same keys in several.
 */
internal object GlobalShortcuts {
    /** A running program that wants to hear of its keys. */
    class Live(val installId: String, val session: ShortcutKeeper.Session) {
        val pid: Int get() = session.pid
        /** Null: unknown. KeePassXC may have said nothing yet that tells (PortalCalls.programOf), but its window does. */
        val program: String? get() = session.program
            ?: KeePassXc.PROGRAM.takeIf { NativeBridge.openWindows().any { it.pid == pid && KeePassXc.isWindow(it) } }
    }

    /** The kernel cuts a program's name there. */
    const val NAME_LENGTH = 15
    /** A popup of the program may raise the on-screen keyboard for this long. */
    private const val KEYBOARD_MS = 60_000L

    private val live = CopyOnWriteArrayList<Live>()
    /** Writing to a program may block. */
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-shortcuts").apply { isDaemon = true } }

    // Main thread.
    /** Whose shortcut a key that is down was. */
    private val down = HashMap<Int, Pair<Live, String>>()
    @Volatile private var softAt = 0L

    /** The name the program of the command line [exec] goes by in [KeysStore]. */
    fun programOf(exec: String): String? =
        EntryLauncher.execArgv0(DesktopEntryFile.splitExec(exec).command)?.substringAfterLast('/')?.take(NAME_LENGTH)

    /** Nothing can be kept for it. */
    fun unknown(pid: Int) {
        Log.w("tawc", "shortcuts: no name for the program of process $pid")
    }

    /** For people: the name of its tile, if it has a window. */
    fun nameOf(context: Context, pid: Int, program: String): String {
        val windows = NativeBridge.openWindows()
        return windows.firstOrNull { it.pid == pid && it.desktopName.isNotEmpty() }?.desktopName
            ?: ScreenShares.requesterName(program, windows) ?: program
    }

    /** For the portal of [installId]. */
    fun keeper(context: Context, installId: String): ShortcutKeeper = object : ShortcutKeeper {
        private val store = KeysStore.of(context, installId)

        override fun opened(session: ShortcutKeeper.Session) {
            live += Live(installId, session)
        }

        override fun closed(session: ShortcutKeeper.Session) {
            live.removeIf { it.session === session }
        }

        override fun known(session: ShortcutKeeper.Session): List<PortalShortcut> =
            session.program?.let { store.load().of(it).shortcuts.map(::told) }.orEmpty()

        override fun ask(session: ShortcutKeeper.Session, wanted: List<WantedShortcut>, done: (List<PortalShortcut>?) -> Unit) {
            val program = session.program ?: run {
                unknown(session.pid)
                return done(null)
            }
            val old = store.load().of(program).shortcuts.associateBy { it.id }
            val fields = wanted.distinctBy { it.id }.map { w ->
                Shortcut(w.id, w.about.ifEmpty { w.id }, if (w.id in old) old[w.id]?.combo else KeyCombo.parse(w.preferred))
            }
            Questions.ask(context, Questions.Keys(installId, program, nameOf(context, session.pid, program), fields)) { answer ->
                if (answer == null) return@ask done(null)
                save(context, installId, program, when (answer) {
                    is Questions.Chosen.Saved -> answer.shortcuts
                    // Asked and answered: not again at each start of the program.
                    Questions.Chosen.Cancelled -> fields.map { old[it.id] ?: it.copy(combo = null) }
                })
                done(known(session).filter { k -> fields.any { it.id == k.id } })
            }
        }
    }

    private fun told(s: Shortcut) = PortalShortcut(s.id, s.about, s.combo?.text)

    /** Saves the [shortcuts] of [program], and may take their keys away from others. Tells who runs. */
    fun save(context: Context, installId: String, program: String, shortcuts: List<Shortcut>, types: Boolean? = null) {
        val store = KeysStore.of(context, installId)
        val before = store.load()
        val taken = shortcuts.mapNotNullTo(HashSet()) { it.combo }
        for (other in before.programs) {
            if (other.name == program || other.shortcuts.none { it.combo in taken }) continue
            store.update(other.name) { p -> p.with(p.shortcuts.filter { it.combo in taken }.map { it.copy(combo = null) }) }
        }
        store.update(program) { p -> p.with(shortcuts).copy(types = types ?: p.types) }
        val after = store.load()
        for (l in live) {
            val name = l.program?.takeIf { l.installId == installId } ?: continue
            val now = after.of(name).shortcuts
            if (now != before.of(name).shortcuts) sender.execute { l.session.changed(now.map(::told)) }
        }
    }

    fun running(installId: String, program: String): Live? = live.lastOrNull { it.installId == installId && it.program == program }

    /**
     * [combo] was pressed in [target]. True: it is a program's, and the
     * window doesn't get it. [soft]: on the on-screen keyboard. Main thread.
     */
    fun pressed(target: TypeTarget, combo: KeyCombo, soft: Boolean): Boolean {
        val context = me.phie.tawc.Screens.context ?: return false
        if (target.installId.isEmpty()) return false
        val (program, shortcut) = KeysStore.of(context, target.installId).load().find(combo) ?: return false
        val running = running(target.installId, program.name)
        // In its own windows it does what it likes with it.
        if (KeePassXc.isProgram(program.name) && (running == null || running.pid != target.pid)) {
            KeePassAutoType.start(context, target, program.name, shortcut.id, soft)
            return true
        }
        if (running == null) return false
        down[combo.key] = running to shortcut.id
        activate(running, shortcut.id, soft)
        return true
    }

    fun activate(to: Live, id: String, soft: Boolean) {
        softAt = if (soft) SystemClock.uptimeMillis() else 0L
        val at = SystemClock.uptimeMillis()
        AppPower.wake(to.pid)
        sender.execute { to.session.activated(id, at) }
    }

    /** Main thread. */
    fun released(key: Int) {
        val (to, id) = down.remove(key) ?: return
        val at = SystemClock.uptimeMillis()
        sender.execute { to.session.deactivated(id, at) }
    }

    /** A window that opens now may be the answer to a shortcut pressed on the on-screen keyboard, which it needs then. */
    fun raisesKeyboard(): Boolean = softAt != 0L && SystemClock.uptimeMillis() - softAt < KEYBOARD_MS

    /** The program has begun to type: its popup is gone. */
    fun typed() {
        softAt = 0L
    }

    /**
     * The program of the window [activityId] minimized it. One with a
     * shortcut may do that to type into the window used before
     * (KeePassXC's own button), so that one comes to the front. Main thread.
     */
    fun minimized(context: Context, activityId: String): Boolean {
        val window = NativeBridge.openWindows().firstOrNull { it.activityId == activityId } ?: return false
        if (window.pid <= 0 || live.none { it.pid == window.pid }) return false
        val target = TypeTarget.lastUsed(window.installId, window.pid) ?: return false
        Handler(Looper.getMainLooper()).post { target.toFront(context) }
        return true
    }
}
