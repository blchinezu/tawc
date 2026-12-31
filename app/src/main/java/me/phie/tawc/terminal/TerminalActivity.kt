package me.phie.tawc.terminal

import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.DeskFullscreen
import me.phie.tawc.KeyboardAndMouse
import me.phie.tawc.R
import me.phie.tawc.RecentsBlur
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.TawcActivity
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.IconLoader
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockCover
import me.phie.tawc.sync.PassphraseDialog
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.zerotier.ZtGate

/**
 * One terminal window ([TerminalWindow], notes/terminal.md "Windows"): only
 * the terminal and its row of keys. Closes with what runs in it, except for a
 * lost SSH connection, which Enter starts again, and if the user wants it to
 * stay ([TerminalLook.keepOpen]). Leaving it with Back keeps
 * it open; swiping its card away closes it.
 */
class TerminalActivity : TawcActivity(), TerminalPane.Host {
    private lateinit var terminal: TerminalWindow
    private lateinit var pane: TerminalPane
    private lateinit var root: FrameLayout
    private val recentsBlur = RecentsBlur(this, { root })

    /** It goes by itself, not because it was swiped away. */
    private var closes = false
    private var loaded = false
    private var shownLook = TerminalLook()
    private var scale = WindowScale.DEFAULT
    private var barsHidden = false

    private var connecting = false

    private lateinit var lockCover: LockCover

    /** The connection waits for a lock or the VPN, which ask in screens of their own. */
    private var asking = false
    private var topResumed = false

    /** The output of the attempt that the next one goes on from. */
    private var before: String? = null

    /** Something ran in it, so there is something to see. */
    private var ran = false

    /** A terminal needs no more than 60 Hz. */
    override fun usualRateIsEnough(): Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val window = TerminalWindows.idOf(intent)?.let(TerminalWindows::get) ?: TerminalWindows.restore(intent)
        val method = InstallationMethod.forKey(this, TawcrootMethod.KEY) as? TawcrootMethod
        if (window == null || method == null) {
            // A card from before TAWC was closed, and what ran in it is gone.
            closes = true
            finishAndRemoveTask()
            return
        }
        terminal = window
        Screens.windowOn(window.id, this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pane = TerminalPane(this, window.installId, method, this)
        root.addView(pane.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false)
        WindowCompat.getInsetsController(getWindow(), root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                if (barsHidden) WindowInsetsCompat.Type.displayCutout()
                else WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            // Not the root's: the cover for the recent apps fills that.
            pane.view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard))
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })
        describe(window.name, window.iconPath)
        (window.session ?: window.ended)?.let {
            ran = true
            pane.adopt(listOf(it))
            pane.show(it)
        }
        lockCover = LockCover(this, window.id, { ran }) { pane.focus() }
        follow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectAgain()
    }

    private class Loaded(val look: TerminalLook, val scale: WindowScale, val lock: DistroLock.TileLock?, val distroLocked: Boolean)

    /** The settings, and edits made while it is open; the first of them start the shell. */
    private fun follow() {
        val before = LauncherStore.writes.value
        lifecycleScope.launch { KeyboardAndMouse.connected.collect { barsChanged() } }
        lifecycleScope.launch {
            combine(LauncherStore.writes, WindowScale.changes) { writes, _ -> writes }.collectLatest { writes ->
                val new = withContext(Dispatchers.IO) { load() }
                shownLook = new.look
                scale = new.scale
                pane.keysBar = shownLook.keysBar
                pane.keepScreenOn = shownLook.keepScreenOn
                terminal.keepOpen = shownLook.keepOpen
                pane.textScale = new.scale.text
                displayRate.minRate = new.scale.minRate
                recentsBlur.enabled = new.scale.blurRecents
                // As for the home of a locked distro.
                recentsBlur.noPicture = new.distroLocked || new.lock != null
                lockCover.follow(
                    if (new.lock != DistroLock.TileLock.EACH_TIME) null
                    else LockCover.Guard(terminal.installId, DistroLock.Tile(terminal.entryId, terminal.name)),
                )
                val first = !loaded
                loaded = true
                barsChanged()
                if (first) {
                    // A connection that ended is made again when Android had to rebuild the window.
                    if (terminal.session == null && terminal.ended == null) start()
                }
                if (writes != before) followLook()
            }
        }
    }

    private fun load(): Loaded {
        val entries = LauncherStore(applicationContext).load(terminal.installId)
        val distro = InstallationStore(applicationContext).load(terminal.installId)
        return Loaded(
            TerminalLook.of(
                entries?.fields(terminal.entryId)?.term, entries?.fields(LauncherEntry.Builtin.TERM.id)?.term,
                distro?.run?.asTerminal(), Settings.everywhere.run?.asTerminal(),
            ),
            WindowScale.load(applicationContext, terminal.installId, terminal.entryId),
            DistroLock.tileLock(applicationContext, terminal.installId, terminal.entryId),
            distro?.locked == true,
        )
    }

    private suspend fun followLook() {
        val found = withContext(Dispatchers.IO) { EntryLauncher.find(applicationContext, terminal.installId, terminal.entryId) }
        (found as? EntryLauncher.Found.Entry)?.entry?.let { describe(it.name, it.iconPath) }
    }

    /** Android's bars are hidden if the tile says so, or while a keyboard and
     *  mouse are connected (notes/battery.md "Fullscreen with keyboard and mouse"). */
    private fun barsChanged() {
        if (!loaded) return
        barsHidden = shownLook.hideBars || scale.deskFullscreenOn(Screens.of(this), fills = !isInMultiWindowMode) != DeskFullscreen.OFF
        WindowCompat.getInsetsController(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (barsHidden) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** Its card in the recent apps: the tile's name and icon, not the title a program sets, which may give something away. */
    private fun describe(name: String, iconPath: String) {
        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) {
                val size = (CARD_ICON_DP * resources.displayMetrics.density).toInt()
                IconLoader.appIcon(iconPath, size) ?: getDrawable(R.drawable.ic_terminal_fallback)?.toBitmap(size, size)
            }
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(name, icon))
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        barsChanged()
    }

    /** Hovering, scrolling: that a mouse is one. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        KeyboardAndMouse.moved(event)
        return super.dispatchGenericMotionEvent(event)
    }

    // --- What runs in it ---

    private fun start() {
        if (terminal.command != null) run(terminal.command) else if (terminal.ssh) connect() else run(null)
    }

    private fun run(command: TerminalPane.CommandTab?) {
        val session = pane.spawn(command)
            // It said why.
            ?: return close()
        TerminalSessions.add(terminal.installId, session)
        terminal.session = session
        terminal.ended = null
        ran = true
        pane.show(session)
        before?.let { pane.print(session, it.replace("\n", "\r\n")) }
        before = null
        SyncEngine.opened(terminal.installId)
    }

    /** The tile was tapped again: that asks for a connection. */
    private fun connectAgain() {
        if (!terminal.connectAgain) return
        terminal.connectAgain = false
        if (terminal.ssh && terminal.session == null) connect()
    }

    private fun connect() {
        if (connecting) return
        connecting = true
        lifecycleScope.launch {
            try {
                val inst = withContext(Dispatchers.IO) { InstallationStore(applicationContext).load(terminal.installId) } ?: return@launch close()
                asking = true
                // Without a connection nothing of the distro may run any more.
                DistroLock.runWhenUnlocked(this@TerminalActivity, inst, DistroLock.Tile(terminal.entryId, terminal.name)) {
                    ZtGate.runWhenConnected(this@TerminalActivity, inst.id) {
                        asking = false
                        if (!isDestroyed && terminal.session == null) connectNow()
                    }
                }
            } finally {
                connecting = false
            }
        }
    }

    private fun connectNow() {
        lifecycleScope.launch {
            val connection = withContext(Dispatchers.IO) { SshConnection.of(applicationContext, terminal.installId, terminal.entryId) }
            // Its tile was deleted.
            if (connection == null) return@launch close()
            if (terminal.session != null) return@launch
            if (connection.sshMissing) return@launch askToInstall()
            val waits = SyncEngine.status.value[terminal.installId]?.passwordsWait.orEmpty()
            if (terminal.entryId in waits && passphraseAsked.add("${terminal.installId}/${terminal.entryId}")) {
                PassphraseDialog.show(this@TerminalActivity) { if (!isDestroyed && terminal.session == null) connectNow() }
                return@launch
            }
            terminal.passwords = connection.passwords
            terminal.hop = connection.hop
            terminal.sshs = connection.sshs
            run(TerminalPane.CommandTab(connection.command, terminal.name, held = false))
        }
    }

    private fun askToInstall() {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ssh_missing_title)
            .setMessage(R.string.ssh_missing)
            .setPositiveButton(R.string.ssh_missing_install) { _, _ -> install() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> close() }
            .setOnCancelListener { close() }
            .show()
        dialog.setCanceledOnTouchOutside(false)
    }

    private fun install() {
        lifecycleScope.launch {
            val command = withContext(Dispatchers.IO) {
                runCatching { SshConnection.installCommand(applicationContext, terminal.installId) }.getOrNull()
            }
            if (command == null) {
                Toast.makeText(this@TerminalActivity, R.string.ssh_missing_unknown, Toast.LENGTH_LONG).show()
                return@launch close()
            }
            terminal.installing = true
            run(TerminalPane.CommandTab(command, terminal.name, held = false))
        }
    }

    // --- TerminalPane.Host ---

    override fun onStarted(session: TerminalSession) = TerminalWindows.changed()

    override fun onOutput(session: TerminalSession) {
        if (session !== terminal.session || terminal.installing) return
        val typer = terminal.passwords?.takeUnless { it.done }
        val hop = terminal.hop
        if (typer == null && hop == null) return
        val line = pane.cursorLine(session)
        if (hop?.back(line) { pane.linesAbove(session, 2) } != null) {
            // Only the entry machine is left. Its answer to an exit isn't known, so not one typed there.
            TerminalSessions.hangUp(listOf(session))
            return
        }
        val mode = pane.lineMode(session) ?: return
        (hop?.output(line, connected = !mode.wholeLines, SystemClock.elapsedRealtime()) ?: typer?.output(line, mode.wholeLines, mode.echo))
            ?.let { session.write("$it\r") }
    }

    override fun onInput(session: TerminalSession) {
        val typer = terminal.passwords?.takeUnless { it.done }
        val hop = terminal.hop
        if (typer == null && hop == null) return
        val mode = pane.lineMode(session) ?: return
        typer?.typed(pane.cursorLine(session), mode.wholeLines)
        hop?.typed(connected = !mode.wholeLines, SystemClock.elapsedRealtime())
        if (hop?.isDone == true) terminal.hop = null
    }

    override fun onTitle(session: TerminalSession) {
        if (session.title != SshTile.LOGGED_IN) return
        terminal.passwords?.stop()
        terminal.hop?.reached()
        if (terminal.hop?.isDone == true) terminal.hop = null
    }

    override fun onSessionExited(session: TerminalSession) {
        TerminalSessions.remove(terminal.installId, session)
        if (terminal.session !== session) return
        terminal.passwords?.stop()
        val hop = terminal.hop
        terminal.hop = null
        val code = session.exitStatus
        val installed = terminal.installing && code == 0
        val refused = !terminal.installing && hop?.refused(code, SystemClock.elapsedRealtime()) == true
        // A failed install, a lost connection. Any other end is the user's own exit, whatever the last command there said.
        val failed = when {
            terminal.installing -> code != 0
            hop?.end != null -> hop.end == EntryHop.End.LOST
            else -> terminal.ssh && code == SshTile.CONNECTION_FAILED &&
                // The terminal's own message about the end is below, after an empty line.
                !SshEnd.isLogout(pane.linesAbove(session, terminal.sshs + 3), terminal.sshs)
        }
        terminal.installing = false
        when {
            TerminalWindows.get(terminal.id) == null -> close()
            installed || refused -> {
                terminal.session = null
                if (refused) {
                    SshConnection.typeOn(hop!!.entry)
                    before = "${session.emulator?.screen?.transcriptText.orEmpty()}\n${getString(R.string.ssh_typed)}\n"
                }
                connect()
            }
            terminal.keep() || failed -> {
                terminal.session = null
                showEnded(session)
            }
            else -> close()
        }
    }

    /** Nothing runs any more, but what was last seen stays. */
    private fun showEnded(session: TerminalSession) {
        TerminalWindows.changed()
        // Out of a full-screen program's picture, which didn't get to clean up.
        pane.print(session, "$LEAVE_FULL_SCREEN\r\n${getString(if (terminal.ssh) R.string.ssh_ended else R.string.term_ended)}\r\n")
    }

    override fun onEnterAfterExit(session: TerminalSession) {
        if (terminal.ssh) connect() else if (terminal.ended === session) close() else onSessionExited(session)
    }

    private fun close() {
        closes = true
        TerminalWindows.forget(terminal.id)
        finishAndRemoveTask()
    }

    // --- Lifecycle ---

    override fun onStart() {
        super.onStart()
        visible(true)
    }

    override fun onStop() {
        visible(false)
        super.onStop()
    }

    private fun visible(yes: Boolean) {
        if (!::terminal.isInitialized) return
        terminal.visible = yes
        TerminalWindows.changed()
    }

    override fun onResume() {
        super.onResume()
        if (!::terminal.isInitialized) return
        Screens.windowOn(terminal.id, this)
        barsChanged()
        pane.onResume()
        connectAgain()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!::terminal.isInitialized) return
        topResumed = isTopResumedActivity
        // Back from the question without a yes: an empty window is of no use.
        if (isTopResumedActivity && asking && !ran) {
            root.postDelayed({ if (asking && topResumed && !ran && !isDestroyed) close() }, ANSWER_MS)
        }
        if (isTopResumedActivity) {
            terminal.usedAt = SystemClock.elapsedRealtime()
            connectAgain()
        }
        recentsBlur.topResumed(isTopResumedActivity)
    }

    override fun onDestroy() {
        if (::terminal.isInitialized) {
            pane.detach()
            if (isFinishing && !closes) TerminalWindows.close(terminal.id)
        }
        super.onDestroy()
    }

    private companion object {
        const val CARD_ICON_DP = 96
        const val ANSWER_MS = 1000L

        /** Tiles whose passwords came from another device: once is enough, the user can type them too. */
        val passphraseAsked = HashSet<String>()

        /** Main screen, no mouse reports, cursor shown, plain text. */
        const val LEAVE_FULL_SCREEN = "\u001b[?1049l\u001b[?1000l\u001b[?1002l\u001b[?1006l\u001b[?25h\u001b[0m"
    }
}
