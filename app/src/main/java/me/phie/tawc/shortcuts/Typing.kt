package me.phie.tawc.shortcuts

import android.content.Context
import android.os.SystemClock
import me.phie.tawc.R
import me.phie.tawc.battery.AppPower
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.notify.KeyTyper
import me.phie.tawc.notify.RemoteDesktopPortal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Types what a program sends to [RemoteDesktopPortal] into the window the
 * user was in last (notes/shortcuts.md): only in the program's own distro,
 * and only if the user allowed it to that program once.
 */
internal class Typing(private val context: Context, private val installId: String) : KeyTyper {
    private class Sending(val program: String, val run: TypingRun) {
        /** Nothing was typed yet: its own dialog is up, or about to go. */
        @Volatile var waits = true
        var wokenAt = 0L
    }

    override fun ask(session: KeyTyper.Session, answer: (Boolean?) -> Unit) {
        val program = session.program ?: run {
            GlobalShortcuts.unknown(session.pid)
            return answer(null)
        }
        fun started(yes: Boolean?) {
            if (yes == true) sending[session] = Sending(program, run(session.pid))
            answer(yes)
        }
        val store = KeysStore.of(context, installId)
        if (store.load().of(program).types) return started(true)
        Questions.ask(context, Questions.Typing(installId, program, GlobalShortcuts.nameOf(context, session.pid, program))) { yes ->
            if (yes == true) store.update(program) { it.copy(types = true) }
            started(yes)
        }
    }

    private fun run(pid: Int) = TypingRun(
        SystemClock::elapsedRealtime,
        choose = { TypeTarget.lastUsed(installId, pid) },
        settle = { settle(context, it) },
    )

    override fun key(session: KeyTyper.Session, key: KeyTyper.Key, pressed: Boolean, done: (String?) -> Unit) = executor.execute {
        val s = sending[session] ?: return@execute done(context.getString(R.string.type_not_allowed))
        // Taken back while it runs.
        if (pressed && !KeysStore.of(context, installId).load().of(s.program).types) {
            s.run.release()
            return@execute done(context.getString(R.string.type_not_allowed))
        }
        if (s.waits) {
            s.waits = false
            GlobalShortcuts.typed()
        }
        // In the background it would soon stand still, in the middle of a password.
        val now = SystemClock.elapsedRealtime()
        if (now - s.wokenAt > WAKE_MS) {
            s.wokenAt = now
            AppPower.wake(session.pid)
        }
        done(s.run.key(key, pressed)?.let { context.getString(text(it)) })
    }

    override fun closed(session: KeyTyper.Session) = executor.execute { sending.remove(session)?.run?.release() }

    private fun text(why: Refusal) = when (why) {
        Refusal.NO_WINDOW -> R.string.type_no_window
        Refusal.NOT_IN_FRONT -> R.string.type_not_in_front
        Refusal.NO_KEY -> R.string.type_no_key
        Refusal.NO_TEXT_FIELD -> R.string.type_no_text_field
    }

    companion object {
        private const val WAKE_MS = 2_000L
        /** For the window behind a dialog that has just closed. */
        private const val FOCUS_MS = 400L
        private const val FRONT_MS = 3_000L
        private const val POLL_MS = 20L

        private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-typing").apply { isDaemon = true } }
        private val sending = ConcurrentHashMap<KeyTyper.Session, Sending>()

        /** Gives [target] the keyboard; false if it doesn't get it. Blocking. */
        fun settle(context: Context, target: TypeTarget): Boolean {
            if (await(FOCUS_MS) { target.isFocused }) return true
            target.toFront(context)
            return await(FRONT_MS) { target.isFocused }
        }

        private fun await(ms: Long, what: () -> Boolean): Boolean {
            val until = SystemClock.uptimeMillis() + ms
            while (!what()) {
                if (SystemClock.uptimeMillis() >= until) return false
                Thread.sleep(POLL_MS)
            }
            return true
        }

        /**
         * [window] closed. If its program is about to type, that was its own
         * dialog: the window it types into comes to the front, whatever
         * Android would show now. Main thread.
         */
        fun windowGone(context: Context, window: OpenWindow) {
            if (!window.visible || window.pid <= 0) return
            if (sending.none { (session, s) -> session.pid == window.pid && s.waits }) return
            TypeTarget.lastUsed(window.installId, window.pid)?.toFront(context)
        }
    }
}
