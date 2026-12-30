package me.phie.tawc.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import com.termux.shared.termux.extrakeys.ExtraKeysConstants
import com.termux.shared.termux.extrakeys.ExtraKeysInfo
import com.termux.shared.termux.extrakeys.ExtraKeysView
import com.termux.shared.termux.extrakeys.SpecialButton
import com.termux.shared.termux.terminal.io.TerminalExtraKeys
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import me.phie.tawc.R
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.Settings
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.compositor.KeyPresses
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.keepsScreenOn
import me.phie.tawc.shortcuts.ShortcutKeys
import me.phie.tawc.shortcuts.TerminalTarget
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference

/**
 * A terminal surface, for a [TerminalActivity] or the home screen's tabs:
 * interactive shells into one installed rootfs, built on termux's vendored
 * terminal-emulator/terminal-view modules (Apache-2.0; see
 * settings.gradle.kts). The termux JNI forks the pty pair and execs
 * tawcroot as the pty child ([TawcrootMethod.ptyShellExec]), so the
 * in-rootfs shell gets a real controlling tty — readline, job control
 * and curses apps work, unlike a pipe-fed spawn. No
 * compositor involvement: the Wayland env vars are set but nothing
 * waits for the socket, so the terminal works with the graphics stack
 * cold.
 *
 * One [TerminalView] shows whichever session [show] was last given
 * (termux-app's own multi-session pattern — background sessions keep a
 * stale pty size until shown). Which one that is and what closes is up to
 * [host]; this class spawns sessions, is their client while attached, and
 * reports exits and title changes.
 *
 * tawcroot-only: chroot spawns via su and proot is dev-only.
 */
internal class TerminalPane(
    private val activity: AppCompatActivity,
    private val distroId: String,
    private val method: TawcrootMethod,
    private val host: Host,
) : TerminalViewClient, TerminalSessionClient {

    interface Host {
        /** [session]'s shell exited. */
        fun onSessionExited(session: TerminalSession)
        /** Some session's title changed (settled); relabel tabs. */
        fun onTitlesChanged() {}
        /** [session]'s program wrote something. */
        fun onOutput(session: TerminalSession) {}
        /** The user is about to press a key in it. */
        fun onInput(session: TerminalSession) {}
        /** Its title is another one right now. */
        fun onTitle(session: TerminalSession) {}
        /** Its shell was started. */
        fun onStarted(session: TerminalSession) {}
        /** Enter, in a session that ended but is still shown. */
        fun onEnterAfterExit(session: TerminalSession) = onSessionExited(session)
    }

    private val store = InstallationStore(activity)
    private val density = activity.resources.displayMetrics.density
    private val terminalView: TerminalView
    private val extraKeysView: ExtraKeysView
    // Volatile: [focusedTty] reads them off the main thread.
    @Volatile private var activeSession: TerminalSession? = null
    private var fontSizePx = fontSizePx()
    @Volatile private var detached = false

    /** Uptime at which it last got the keyboard. */
    @Volatile var usedAt = 0L
        private set

    /** Those of other programs ([me.phie.tawc.shortcuts.GlobalShortcuts]). */
    private val shortcutKeys = ShortcutKeys { activeSession?.let { TerminalTarget(it, distroId) } }
    /** Alt and Shift of the key being pressed, from the keyboard or the extra keys. */
    private var altDown = false
    private var shiftDown = false
    /** The key is another program's ([type]). */
    private var typing = false

    /** Those this pane is the client of. */
    private val driven = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<TerminalSession, Boolean>())

    /** The row of keys below the terminal. */
    var keysBar = true
        set(value) {
            field = value
            extraKeysView.visibility = if (value) View.VISIBLE else View.GONE
        }

    /** The screen stays on while the window is visible, not just while something happens. */
    var keepScreenOn = false
        set(value) {
            if (field == value) return
            field = value
            activity.window.keepsScreenOn = value
        }

    /** Multiplies the text size; null: as in TAWC's settings. */
    var textScale: Float? = null
        set(value) {
            field = value
            applyTextSize()
        }

    /** Black column: terminal, extra keys. */
    val view: LinearLayout

    init {
        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        terminalView = TerminalView(activity, null).apply {
            setTerminalViewClient(this@TerminalPane)
            setTextSize(fontSizePx)
            // Bundled so glyph widths don't depend on the OEM's
            // "monospace" (a non-mono one gets per-glyph stretched).
            ResourcesCompat.getFont(activity, R.font.hack_regular)?.let { setTypeface(it) }
            setBackgroundColor(Color.BLACK)
            // Key events only reach the view when it can hold focus —
            // termux sets this in XML (activity_termux.xml); the view
            // itself doesn't.
            isFocusableInTouchMode = true
            // Out of touch mode the highlight greys the black terminal.
            defaultFocusHighlightEnabled = false
            viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) usedAt = SystemClock.uptimeMillis() }
        }
        view.addView(terminalView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Termux's extra-keys row (ESC/arrows/CTRL/...) between the
        // terminal and the IME. Same default layout and per-row height
        // as termux; held CTRL/ALT/SHIFT/FN state is consumed via the
        // read*Key() client callbacks below. Targets the view, not a
        // session, so tab switches need no extra-keys work.
        val extraKeysInfo = ExtraKeysInfo(
            EXTRA_KEYS_CONFIG, EXTRA_KEYS_STYLE, ExtraKeysConstants.CONTROL_CHARS_ALIASES,
        )
        val rowHeightPx = EXTRA_KEYS_ROW_HEIGHT_DP * density
        extraKeysView = ExtraKeysView(activity, null).apply {
            setExtraKeysViewClient(TerminalExtraKeys(terminalView))
            setBackgroundColor(Color.BLACK)
        }
        val extraKeysHeightPx = (rowHeightPx * extraKeysInfo.matrix.size + 0.5f).toInt()
        view.addView(extraKeysView, LinearLayout.LayoutParams(MATCH_PARENT, extraKeysHeightPx))
        extraKeysView.reload(extraKeysInfo, rowHeightPx)
        panes += WeakReference(this)
    }

    /** Become the client of [sessions] (already running). */
    fun adopt(sessions: List<TerminalSession>) {
        for (s in sessions) {
            driven += s
            s.updateTerminalSessionClient(this)
        }
    }

    /**
     * Stop driving the sessions. They keep running under a
     * [DetachedTerminalClient].
     */
    fun detach() {
        if (detached) return
        detached = true
        panes.removeAll { it.get().let { pane -> pane == null || pane === this } }
        view.removeCallbacks(relabel)
        view.removeCallbacks(endScreenHold)
        // Nobody else ends it now.
        activity.window.keepsScreenOn = false
        for (s in driven) s.updateTerminalSessionClient(DetachedTerminalClient(distroId))
        driven.clear()
        activeSession = null
    }

    fun onResume() {
        // Terminal scale may have changed in settings.
        applyTextSize()
        screenUpdated()
    }

    private fun applyTextSize() {
        val size = fontSizePx()
        if (size == fontSizePx) return
        fontSizePx = size
        terminalView.setTextSize(size)
    }

    /** Write [text] on [session]'s screen, as if its program had. */
    fun print(session: TerminalSession, text: String) {
        val bytes = text.toByteArray()
        session.emulator?.append(bytes, bytes.size)
        if (session === activeSession) screenUpdated()
    }

    /** How the terminal takes what is typed: in [wholeLines] or key by key, and whether it shows it ([echo]). */
    class LineMode(val wholeLines: Boolean, val echo: Boolean)

    /** Null when there is none any more. */
    fun lineMode(session: TerminalSession): LineMode? {
        if (!session.isRunning || session.pid <= 0) return null
        val fd = runCatching { MASTER_FD.getInt(session) }.getOrNull() ?: return null
        val mode = NativeBridge.nativeTtyMode(fd).takeIf { it >= 0 } ?: return null
        return LineMode(wholeLines = mode and 1 != 0, echo = mode and 2 != 0)
    }

    /** The line with the cursor, with the rows it was wrapped from. */
    fun cursorLine(session: TerminalSession): String = session.emulator?.let(ScreenLines::atCursor).orEmpty()

    /** Up to [count] lines over that one, from the top. */
    fun linesAbove(session: TerminalSession, count: Int): List<String> = session.emulator?.let { ScreenLines.above(it, count) }.orEmpty()

    /** Show [session] and pop the keyboard. */
    fun show(session: TerminalSession) {
        activeSession = session
        // attachSession resets emulator/top-row state and updateSize()s,
        // (re)initializing or SIGWINCHing the pty for the current view.
        terminalView.attachSession(session)
        terminalView.onScreenUpdated()
        showSoftKeyboard()
    }

    /** No tab shown (the apps tab is selected). */
    fun hide() {
        activeSession = null
    }

    /** The terminal takes keys again. */
    fun focus() {
        if (activeSession != null) showSoftKeyboard()
    }

    private fun showSoftKeyboard() {
        terminalView.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (terminalView.hasWindowFocus()) {
            // Post: a just-shown view isn't laid out yet.
            terminalView.post { imm.showSoftInput(terminalView, 0) }
            return
        }
        // Cold start or onNewIntent: the IME ignores a window without
        // focus, so wait for it.
        val observer = terminalView.viewTreeObserver
        observer.addOnWindowFocusChangeListener(object : ViewTreeObserver.OnWindowFocusChangeListener {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (!hasFocus) return
                terminalView.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                if (activeSession != null && terminalView.hasFocus()) imm.showSoftInput(terminalView, 0)
            }
        })
    }

    /**
     * Spawn a fresh shell session, or toast and return null on failure:
     * ptyShellExec fails closed (IOException) on a bad external bind —
     * revoked all-files access, missing host dir
     * (notes/external-binds.md). The user fixes it under Manage binds /
     * settings.
     *
     * [CommandTab.exec] (a launcher entry's Exec line) runs wrapped in
     * the hold-open trailer so its output survives exit until a
     * keypress, unless it isn't to be [CommandTab.held]; [CommandTab.label]
     * names the tab until an OSC title arrives ([labelFor]).
     */
    fun spawn(command: CommandTab?): TerminalSession? {
        // GUI programs typed into the shell start the compositor by
        // connecting; its sockets must be listening first.
        CompositorService.ensureActivation(activity)
        val exec = try {
            me.phie.tawc.zerotier.ZtGate.requireReady(distroId)
            method.ptyShellExec(
                store.rootfsDir(distroId).absolutePath,
                graphics = command?.graphics,
                command = command?.exec?.let { if (command.held) "$it$HOLD_OPEN_TRAILER" else it },
            )
        } catch (e: IOException) {
            Toast.makeText(activity, e.message, Toast.LENGTH_LONG).show()
            return null
        }
        return TerminalSession(
            exec.argv[0],
            exec.cwd,
            exec.argv.toTypedArray(),
            exec.hostEnv.toTypedArray(),
            TRANSCRIPT_ROWS,
            this,
        ).also {
            it.mSessionName = command?.label
            driven += it
        }
    }

    fun labelFor(session: TerminalSession, index: Int): CharSequence {
        val title = session.title?.takeUnless { it.isBlank() }
        // The shipped bashrc defaults title tabs with the cwd
        // (ShellDefaults), so every fresh tab would read `~` — number
        // those by tab position instead, and use the same numbering
        // while no title is set yet. Command tabs carry the launcher
        // entry's name in mSessionName.
        return if (title == null || title == "~") {
            session.mSessionName?.takeUnless { it.isBlank() }
                ?: activity.getString(R.string.terminal_tab_home, index + 1)
        } else {
            title
        }
    }

    /** sp so it follows the system font size; see [Settings.terminalScale]. */
    private fun fontSizePx(): Int {
        val sp = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, DEFAULT_FONT_SIZE_SP, activity.resources.displayMetrics,
        )
        return (sp * (textScale ?: Settings.terminalScale)).toInt().coerceAtLeast(1)
    }

    // ---- TerminalViewClient --------------------------------------------

    // Pinch-zoom disabled: size comes from the terminal scale setting.
    override fun onScale(scale: Float): Float = 1.0f

    override fun onSingleTapUp(e: MotionEvent) {
        showSoftKeyboard()
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false

    // TYPE_NULL input: makes IMEs send discrete key events instead of
    // composing/autocorrecting — same reason the Run dialog uses
    // VISIBLE_PASSWORD. Composing IMEs misbehave against a terminal.
    override fun shouldEnforceCharBasedInput(): Boolean = true

    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

    override fun isTerminalViewSelected(): Boolean = true

    override fun copyModeChanged(copyMode: Boolean) {}

    // System keys (Back, volume) and bare modifiers write nothing.
    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
        if (!e.isSystem) holdScreen()
        altDown = e.isAltPressed
        shiftDown = e.isShiftPressed
        if (shortcutKeys.onKey(e)) return true
        if (keyCode == KeyEvent.KEYCODE_ENTER && !session.isRunning) {
            // For a tab only reachable in the race window before
            // onSessionFinished lands: closes it.
            host.onEnterAfterExit(session)
            return true
        }
        if (!e.isSystem && !KeyEvent.isModifierKey(keyCode)) {
            snapToBottom()
            host.onInput(session)
        }
        return false
    }

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = shortcutKeys.onKey(e)

    override fun onLongPress(event: MotionEvent): Boolean = false

    // Held/locked virtual modifiers from the extra-keys row (matches
    // termux's TermuxTerminalViewClient.readExtraKeysSpecialButton).
    private fun readSpecialButton(button: SpecialButton): Boolean =
        extraKeysView.readSpecialButton(button, true) == true

    override fun readControlKey(): Boolean = readSpecialButton(SpecialButton.CTRL)

    override fun readAltKey(): Boolean = readSpecialButton(SpecialButton.ALT).also { altDown = altDown || it }

    override fun readShiftKey(): Boolean = readSpecialButton(SpecialButton.SHIFT).also { shiftDown = shiftDown || it }

    override fun readFnKey(): Boolean = readSpecialButton(SpecialButton.FN)

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
        holdScreen()
        val alt = altDown
        val shift = shiftDown
        altDown = false
        shiftDown = false
        // The extra keys' Ctrl and Alt with a key of the on-screen keyboard.
        if (!typing && (ctrlDown || alt)) {
            val combo = KeyPresses.comboOf(codePoint)?.let { it.copy(ctrl = ctrlDown, alt = alt, shift = it.shift || shift) }
            if (combo != null && shortcutKeys.press(combo, soft = true)) return true
        }
        // The keyboard's text comes past the window's events.
        activity.onUserInteraction()
        snapToBottom()
        if (codePoint == '\r'.code && !session.isRunning) {
            host.onEnterAfterExit(session)
            return true
        }
        host.onInput(session)
        return false
    }

    /** A key that another program types: the character [codePoint], or else the key [keyCode]. */
    fun type(codePoint: Int, keyCode: Int, ctrl: Boolean, alt: Boolean, shift: Boolean) {
        val session = activeSession ?: return
        if (keyCode != 0) {
            snapToBottom()
            host.onInput(session)
            val mods = (if (ctrl) KeyHandler.KEYMOD_CTRL else 0) or (if (alt) KeyHandler.KEYMOD_ALT else 0) or
                (if (shift) KeyHandler.KEYMOD_SHIFT else 0)
            terminalView.handleKeyCode(keyCode, mods)
            return
        }
        typing = true
        try {
            terminalView.inputCodePoint(KeyCharacterMap.VIRTUAL_KEYBOARD, if (shift) Character.toUpperCase(codePoint) else codePoint, ctrl, alt)
        } finally {
            typing = false
        }
    }

    /** It has the keyboard. Any thread. */
    val isFocused: Boolean get() = !detached && activeSession != null && terminalView.hasWindowFocus()

    val hostActivity: AppCompatActivity get() = activity

    override fun onEmulatorSet() {}

    // ---- TerminalSessionClient -----------------------------------------
    // The pane is the sole client of its sessions; each callback carries
    // the changed session, so display callbacks act
    // only for the shown tab while background sessions keep
    // accumulating transcript via their pty reader threads.

    override fun onTextChanged(changedSession: TerminalSession) {
        host.onOutput(changedSession)
        if (changedSession !== activeSession) return
        holdScreen()
        screenUpdated()
    }

    /**
     * The screen stays on while the shown terminal gets input or its
     * program writes something, then for Android's own timeout. A silent
     * program (`sleep`, a compiler) changes nothing, and neither would a
     * blinking cursor, which only redraws the view.
     */
    private val screenHold = ChangeHold(SCREEN_HOLD_MS)

    private fun holdScreen() {
        // Not for output nobody sees: behind another app, screen off.
        if (detached || terminalView.windowVisibility != View.VISIBLE) return
        if (!screenHold.changed(SystemClock.uptimeMillis())) return
        activity.window.keepsScreenOn = true
        view.postDelayed(endScreenHold, SCREEN_HOLD_MS)
    }

    private val endScreenHold = object : Runnable {
        override fun run() {
            val left = screenHold.left(SystemClock.uptimeMillis())
            if (left > 0) view.postDelayed(this, left) else activity.window.keepsScreenOn = keepScreenOn
        }
    }

    /**
     * onScreenUpdated() that holds the viewport on the same lines when
     * scrolled back, instead of termux's unconditional snap to bottom.
     */
    private fun screenUpdated() {
        val emulator = terminalView.mEmulator
        val topRow = terminalView.topRow
        // Pinned to the bottom, or upstream already shifts (selection).
        if (emulator == null || topRow == 0 || terminalView.isSelectingText) {
            terminalView.onScreenUpdated()
            return
        }
        val shift = emulator.scrollCounter // cleared by onScreenUpdated
        terminalView.onScreenUpdated(true)
        // Once the transcript ring drops the held lines, sit at the oldest.
        terminalView.topRow = maxOf(-emulator.screen.activeTranscriptRows, topRow - shift)
        terminalView.invalidate()
    }

    /** Input while scrolled back jumps to the live screen, like xterm. */
    private fun snapToBottom() {
        if (terminalView.topRow == 0) return
        terminalView.topRow = 0
        terminalView.invalidate()
    }

    // A prompt can set the title twice in a row (a distro
    // PROMPT_COMMAND's `root@<hostname>:~`, then ShellDefaults' `~`),
    // and the two may land in separate output chunks; relabelling on
    // each would flash the long one. Settle first.
    override fun onTitleChanged(changedSession: TerminalSession) {
        host.onTitle(changedSession)
        view.removeCallbacks(relabel)
        view.postDelayed(relabel, TITLE_SETTLE_MS)
    }

    private val relabel = Runnable { if (!detached) host.onTitlesChanged() }

    override fun onSessionFinished(finishedSession: TerminalSession) {
        driven -= finishedSession
        if (finishedSession === activeSession) activeSession = null
        host.onSessionExited(finishedSession)
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (text.isNullOrEmpty()) return
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val item = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return
        val text = item.coerceToText(activity).toString()
        if (text.isEmpty()) return
        holdScreen()
        snapToBottom()
        terminalView.currentSession?.emulator?.paste(text)
    }

    override fun onBell(session: TerminalSession) {}

    override fun onColorsChanged(session: TerminalSession) {}

    override fun onTerminalCursorStateChange(state: Boolean) {}

    override fun setTerminalShellPid(session: TerminalSession, pid: Int) = host.onStarted(session)

    override fun getTerminalCursorStyle(): Int? = TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE

    // ---- logging (both client interfaces route logs through us) --------

    override fun logError(tag: String?, message: String?) {
        Log.e(tag ?: TAG, message ?: "")
    }

    override fun logWarn(tag: String?, message: String?) {
        Log.w(tag ?: TAG, message ?: "")
    }

    override fun logInfo(tag: String?, message: String?) {
        Log.i(tag ?: TAG, message ?: "")
    }

    override fun logDebug(tag: String?, message: String?) {}

    override fun logVerbose(tag: String?, message: String?) {}

    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
        Log.e(tag ?: TAG, message ?: "", e)
    }

    override fun logStackTrace(tag: String?, e: Exception?) {
        Log.e(tag ?: TAG, "", e)
    }

    /** What a new terminal runs: [exec] (a launcher entry's Exec line), or
     *  a plain shell when null; [label] names it; [graphics] is the
     *  entry's override (null = the global setting). */
    data class CommandTab(
        val exec: String?,
        val label: String?,
        val graphics: GraphicsBackend? = null,
        /** An Install apps run ([me.phie.tawc.apps.AppInstallRuns]). */
        val appsRun: Boolean = false,
        /** Started from the apps tab (Install apps, Uninstall, Upgrade
         *  packages): going away selects the apps tab, never closes the app. */
        val backToApps: Boolean = false,
        /** Its last output stays until a key is pressed. */
        val held: Boolean = true,
    )

    /** [Companion.focusedTty] for this pane. */
    private fun focusedTty(): Int {
        if (detached || !terminalView.hasWindowFocus()) return 0
        val pid = activeSession?.pid?.takeIf { it > 0 } ?: return 0
        return try {
            ttyOf(File("/proc/$pid/stat").readText()) ?: 0
        } catch (_: IOException) {
            0
        }
    }

    companion object {
        /** The pane that shows [session]. Any thread. */
        fun showing(session: TerminalSession): TerminalPane? =
            panes.firstNotNullOfOrNull { ref -> ref.get()?.takeIf { !it.detached && it.activeSession === session } }

        /** The sessions of [installId] that are shown in a window. Any thread. */
        fun shown(installId: String): List<TerminalSession> =
            panes.mapNotNull { ref -> ref.get()?.takeIf { !it.detached && it.distroId == installId }?.activeSession }.filter { it.isRunning }

        /** The attached panes, for [focusedTty]. */
        private val panes = java.util.concurrent.CopyOnWriteArrayList<WeakReference<TerminalPane>>()

        /**
         * `tty_nr` of the shell the user is looking at: the one shown in
         * the window with Android focus. 0 for none. Any thread: the
         * compositor gates `wl-paste` on it (notes/clipboard.md).
         */
        fun focusedTty(): Int = panes.firstNotNullOfOrNull { it.get()?.focusedTty()?.takeIf { tty -> tty != 0 } } ?: 0

        /** The pty master, which termux's class keeps to itself. */
        private val MASTER_FD by lazy {
            TerminalSession::class.java.getDeclaredField("mTerminalFileDescriptor").apply { isAccessible = true }
        }

        /**
         * Appended to every command tab before spawn: the session would
         * exit (and [onSessionFinished] drop the tab) the moment the
         * command finishes, vanishing its output. Holding in `read`
         * keeps the shell alive until a keypress, then the normal
         * tab-removal flow runs — no session-lifecycle changes.
         */
        const val HOLD_OPEN_TRAILER =
            "; __c=$?; printf '\\n[exited %d — press any key]\\n' \"\$__c\"; read -rsn1"

        const val TAG = "tawc-terminal"
        const val TITLE_SETTLE_MS = 150L

        /** How long the last change holds the screen on: long enough that
         *  output every few seconds doesn't switch the flag each time. */
        const val SCREEN_HOLD_MS = 5_000L
        const val TRANSCRIPT_ROWS = 4000
        const val DEFAULT_FONT_SIZE_SP = 13f
        // Termux's default extra-keys config and per-row height
        // (TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS and the
        // 37.5dp terminal_toolbar_view_pager in activity_termux.xml).
        const val EXTRA_KEYS_CONFIG =
            "[['ESC','/',{key: '-', popup: '|'},'HOME','UP','END','PGUP'], " +
                "['TAB','CTRL','ALT','LEFT','DOWN','RIGHT','PGDN']]"
        const val EXTRA_KEYS_STYLE = "default"
        const val EXTRA_KEYS_ROW_HEIGHT_DP = 37.5f
    }
}

/** Controlling tty (`tty_nr`, 0 for none) from a `/proc/<pid>/stat`
 *  line; the `(comm)` may itself hold spaces and parentheses. */
internal fun ttyOf(stat: String): Int? {
    val close = stat.lastIndexOf(')')
    if (close < 0) return null
    return stat.substring(close + 1).trim().split(' ').getOrNull(4)?.toIntOrNull()
}
