package me.phie.tawc.shortcuts

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.termux.terminal.TerminalSession
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.notify.KeyTyper
import me.phie.tawc.terminal.TerminalPane
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Why a key couldn't be typed. */
internal enum class Refusal {
    /** No other window of the distro is open. */
    NO_WINDOW,
    /** The window didn't come to the front, or left it. */
    NOT_IN_FRONT,
    /** There is no such key. */
    NO_KEY,
    /** A character no key gives, and the window takes no text now. */
    NO_TEXT_FIELD,
}

/** A window that shortcuts are pressed in and keys are typed into. Any thread, unless it says otherwise. */
internal interface TypeTarget {
    val installId: String
    /** Its program's process, or 0. */
    val pid: Int
    /** Uptime at which it last got the keyboard. */
    val usedAt: Long
    val isOpen: Boolean
    /** It has the keyboard now. */
    val isFocused: Boolean
    /** What shows it. Main thread. */
    val activity: Activity?

    fun toFront(context: Context)

    /** One side of a key. Null: done. */
    fun key(key: KeyTyper.Key, pressed: Boolean): Refusal?

    companion object {
        /** The window of [installId] the user was in last, other than those of [typist], the program that types. */
        fun lastUsed(installId: String, typist: Int): TypeTarget? =
            (NativeBridge.openWindows().filter { it.installId == installId && it.pid != typist }.map(::WindowTarget) +
                TerminalPane.shown(installId).map { TerminalTarget(it, installId) })
                .filter { it.usedAt > 0 }.maxByOrNull { it.usedAt }
    }
}

/** A Linux program's window. */
internal class WindowTarget(private val activityId: String, override val installId: String) : TypeTarget {
    constructor(window: OpenWindow) : this(window.activityId, window.installId)

    private val window: OpenWindow? get() = NativeBridge.openWindows().firstOrNull { it.activityId == activityId }

    override val pid get() = window?.pid ?: 0
    override val usedAt get() = window?.lastFocusedAtMillis ?: 0L
    override val isOpen get() = window != null
    override val isFocused get() = window?.focused == true
    override val activity: Activity? get() = NativeBridge.activityOf(activityId)

    override fun toFront(context: Context) {
        NativeBridge.moveActivityToFront(context, activityId)
    }

    override fun key(key: KeyTyper.Key, pressed: Boolean): Refusal? {
        val typed = when (key) {
            is KeyTyper.Key.Symbol -> NativeBridge.nativeTypeKey(activityId, key.keysym, true, pressed)
            is KeyTyper.Key.Code -> NativeBridge.nativeTypeKey(activityId, key.evdev, false, pressed)
        }
        // typed_key.rs
        return when (typed) {
            0 -> null
            2 -> Refusal.NO_KEY
            3 -> Refusal.NO_TEXT_FIELD
            else -> Refusal.NOT_IN_FRONT
        }
    }
}

/** One of TAWC's own terminals: a window of its own, or a tab on the distro's home. */
internal class TerminalTarget(private val session: TerminalSession, override val installId: String) : TypeTarget {
    /** Rotating the screen makes a new one for the session. */
    private val pane: TerminalPane? get() = TerminalPane.showing(session)
    private val held = HashSet<Int>()

    override val pid get() = session.pid.coerceAtLeast(0)
    override val usedAt get() = pane?.usedAt ?: 0L
    override val isOpen get() = session.isRunning && pane != null
    override val isFocused get() = pane?.isFocused == true
    override val activity: Activity? get() = pane?.hostActivity

    override fun toFront(context: Context) {
        val id = pane?.hostActivity?.taskId ?: return
        val tasks = context.getSystemService(ActivityManager::class.java)?.appTasks ?: return
        runCatching { tasks.firstOrNull { it.taskInfo.taskId == id }?.moveToFront() }
    }

    override fun key(key: KeyTyper.Key, pressed: Boolean): Refusal? {
        val keysym = (key as? KeyTyper.Key.Symbol)?.keysym ?: return Refusal.NO_KEY
        if (keysym in MODIFIERS) {
            if (pressed) held += keysym else held -= keysym
            return null
        }
        if (!pressed) return null
        val code = TerminalKeys.keyCode(keysym)
        val char = if (code == 0) NativeBridge.nativeKeysymChar(keysym) else 0
        if (code == 0 && char == 0) return Refusal.NO_KEY
        val result = CompletableFuture<Boolean>()
        Handler(Looper.getMainLooper()).post {
            val pane = pane?.takeIf { it.isFocused && session.isRunning }
            pane?.type(char, code, ctrl = down(CTRL), alt = down(ALT), shift = down(SHIFT))
            result.complete(pane != null)
        }
        return if (runCatching { result.get(2, TimeUnit.SECONDS) }.getOrDefault(false)) null else Refusal.NOT_IN_FRONT
    }

    private fun down(keys: Set<Int>) = held.any { it in keys }

    private companion object {
        val SHIFT = setOf(0xffe1, 0xffe2)
        val CTRL = setOf(0xffe3, 0xffe4)
        val ALT = setOf(0xffe9, 0xffea)
        /** With Meta and Super, which terminals don't know. */
        val MODIFIERS = SHIFT + CTRL + ALT + setOf(0xffe7, 0xffe8, 0xffeb, 0xffec)
    }
}

/** The keys that aren't characters, for a terminal. Pure. */
internal object TerminalKeys {
    /** Android's code of a keysym, or 0. */
    fun keyCode(keysym: Int): Int = when (keysym) {
        0xff08 -> KeyEvent.KEYCODE_DEL
        0xff09 -> KeyEvent.KEYCODE_TAB
        0xff0d, 0xff8d -> KeyEvent.KEYCODE_ENTER
        0xff1b -> KeyEvent.KEYCODE_ESCAPE
        0xff50 -> KeyEvent.KEYCODE_MOVE_HOME
        0xff51 -> KeyEvent.KEYCODE_DPAD_LEFT
        0xff52 -> KeyEvent.KEYCODE_DPAD_UP
        0xff53 -> KeyEvent.KEYCODE_DPAD_RIGHT
        0xff54 -> KeyEvent.KEYCODE_DPAD_DOWN
        0xff55 -> KeyEvent.KEYCODE_PAGE_UP
        0xff56 -> KeyEvent.KEYCODE_PAGE_DOWN
        0xff57 -> KeyEvent.KEYCODE_MOVE_END
        0xff63 -> KeyEvent.KEYCODE_INSERT
        0xffff -> KeyEvent.KEYCODE_FORWARD_DEL
        in 0xffbe..0xffc9 -> KeyEvent.KEYCODE_F1 + (keysym - 0xffbe)
        else -> 0
    }
}
