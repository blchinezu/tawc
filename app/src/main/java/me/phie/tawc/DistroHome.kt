package me.phie.tawc

import android.content.Intent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.termux.terminal.TerminalSession
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.Installation
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.AppsPane
import me.phie.tawc.terminal.TerminalPane
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalTabBar
import me.phie.tawc.ui.paneTopRowHeightPx

/**
 * A READY distro's home: the [TerminalTabBar] over either the apps tab
 * ([AppsPane]) or the terminal ([TerminalPane], tawcroot only — other
 * methods get just the title). Owns which tab is selected (in memory only; the
 * activity carries it across recreation) and the terminal tab policy
 * (notes/terminal.md "Lifecycle"):
 *
 * - a new tab is always selected; selecting a terminal pops the IME,
 *   selecting apps drops it unless the search field has focus;
 * - a terminal going away (exit or ×) while selected selects its right
 *   neighbour, else its left; the last one closes the app
 *   ([Host.onLastSelectedTerminalClosed]); while apps or another tab is
 *   selected the selection stays ([afterSelectedTabClosed]);
 * - except a run started from the apps tab (Install apps, Uninstall,
 *   Upgrade packages; [TerminalPane.CommandTab.backToApps]), which
 *   returns to the apps tab, rescanned since packages changed.
 */
internal class DistroHome(
    private val activity: AppCompatActivity,
    inst: Installation,
    method: TawcrootMethod?,
    private val host: Host,
) : TerminalPane.Host {

    interface Host {
        fun openDrawer()
        /** Start the `.desktop` editor for result. */
        fun openEditor(intent: Intent)
        /** See [AppsPane.Host.askAndroidDefaultBrowser]. */
        fun askAndroidDefaultBrowser(request: Intent)
        /** Grid scrolled; hide the FAB going down, show it going up. */
        fun onGridScrolled(down: Boolean)
        /** The selected tab changed (FAB, bar styling). */
        fun onSelectionChanged()
        /** The selected terminal went away and no other was left. */
        fun onLastSelectedTerminalClosed()
    }

    val installId = inst.id

    private val bar = TerminalTabBar(activity, DistroRegistry.displayLabel(inst))
    val apps: AppsPane
    private val terminal: TerminalPane?

    /** Shown session, null for the apps tab. */
    private var selected: TerminalSession? = null

    /** Selected terminal tab index, or [TerminalTabBar.APPS]. */
    val selectedIndex: Int
        get() = selected?.let { s -> sessions().indexOfFirst { it === s } } ?: TerminalTabBar.APPS

    val canOpenTerminal: Boolean get() = terminal != null

    /** The tab bar's fill, for the status band above it. */
    val barColor: Int get() = bar.barColor

    val view: LinearLayout

    init {
        view = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        bar.apply {
            onAppsSelected = { selectApps() }
            onTabSelected = { selectTerminal(it) }
            onTabCloseClicked = { closeTab(it) }
            onNewTabClicked = { openTerminal() }
            onDrawerClicked = { host.openDrawer() }
        }
        view.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, activity.paneTopRowHeightPx()))

        val body = FrameLayout(activity)
        apps = AppsPane(activity, inst, object : AppsPane.Host {
            override fun openEditor(intent: Intent) = host.openEditor(intent)
            override fun askAndroidDefaultBrowser(request: Intent) = host.askAndroidDefaultBrowser(request)
            override fun onGridScrolled(down: Boolean) = host.onGridScrolled(down)
            override fun openCommand(exec: String, label: String) =
                openTerminal(TerminalPane.CommandTab(exec, label, backToApps = true))
        })
        body.addView(apps.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        terminal = method?.let { TerminalPane(activity, inst.id, it, this) }
        terminal?.let {
            it.view.visibility = View.GONE
            body.addView(it.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            val running = sessions()
            it.adopt(running)
            running.forEachIndexed { i, s -> bar.addTab(it.labelFor(s, i)) }
        }
        view.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        bar.setSelected(TerminalTabBar.APPS)
    }

    private fun sessions(): List<TerminalSession> = TerminalSessions.list(installId)

    /** An icon at the end of the top row (settings, remote access, info). */
    fun addAction(icon: Int, description: CharSequence, onClick: () -> Unit): android.widget.ImageButton =
        bar.addAction(icon, description, onClick)

    fun setHighlighted(button: android.widget.ImageButton, on: Boolean) = bar.setHighlighted(button, on)

    fun onResume() {
        apps.onResume()
        terminal?.onResume()
    }

    /** Stop driving the views; shells keep running detached. */
    fun destroy() {
        terminal?.detach()
        apps.destroy()
    }

    // ---- selection ---------------------------------------------------------

    fun selectApps() {
        // Coming back from a terminal: packages may have changed.
        if (selected != null) apps.rescan()
        selected = null
        terminal?.hide()
        bar.setSelected(TerminalTabBar.APPS)
        apps.view.visibility = View.VISIBLE
        if (!apps.searchHasFocus) {
            // Before hiding the terminal, so its focus doesn't fall to
            // the search field.
            apps.unfocus()
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
        }
        terminal?.view?.visibility = View.GONE
        host.onSelectionChanged()
    }

    /** Show terminal tab [index] and pop the IME; false if there is none. */
    fun selectTerminal(index: Int): Boolean {
        val pane = terminal ?: return false
        val session = sessions().getOrNull(index) ?: return false
        selected = session
        bar.setSelected(index)
        pane.view.visibility = View.VISIBLE
        apps.view.visibility = View.GONE
        pane.show(session)
        host.onSelectionChanged()
        return true
    }

    /** New tab running [command] (null: a plain shell), selected. */
    fun openTerminal(command: TerminalPane.CommandTab? = null) {
        val pane = terminal ?: return
        if (!me.phie.tawc.zerotier.ZeroTier.isReady(installId)) {
            me.phie.tawc.zerotier.ZtGate.runWhenConnected(activity, installId) { openTerminal(command) }
            return
        }
        val session = pane.spawn(command) ?: return // toast shown
        TerminalSessions.add(installId, session, backToApps = command?.backToApps == true)
        if (command?.appsRun == true) me.phie.tawc.apps.AppInstallRuns.started(activity, installId, session)
        val index = sessions().size - 1
        bar.addTab(pane.labelFor(session, index))
        selectTerminal(index)
    }

    /** Show [session]'s tab; false if it has none here. */
    fun selectSession(session: TerminalSession): Boolean {
        val index = sessions().indexOfFirst { it === session }
        return index >= 0 && selectTerminal(index)
    }

    private fun closeTab(index: Int) {
        val session = sessions().getOrNull(index) ?: return
        if (session.isRunning && session.pid > 0) {
            // The exit lands back in onSessionExited, which removes the
            // tab.
            session.finishIfRunning()
        } else {
            // Already-dead shell (race window before onSessionFinished,
            // or a never-started session): drop the tab directly.
            onSessionExited(session)
        }
    }

    // ---- TerminalPane.Host -------------------------------------------------

    override fun onSessionExited(session: TerminalSession) {
        val index = sessions().indexOfFirst { it === session }
        if (index < 0) return
        val backToApps = TerminalSessions.returnsToApps(session)
        TerminalSessions.remove(installId, session)
        bar.removeTab(index)
        onTitlesChanged()
        if (session !== selected) {
            // Indices shifted under the unchanged selection; restyle
            // (the last tab going drops the bar's dark palette).
            bar.setSelected(selectedIndex)
            host.onSelectionChanged()
            // An install or uninstall finished behind the apps tab.
            if (backToApps && selected == null) apps.rescan()
            return
        }
        when (val next = afterSelectedTabClosed(index, sessions().size, backToApps)) {
            // selectApps rescans while [selected] still names the closed tab.
            AfterClose.Apps -> selectApps()
            AfterClose.CloseApp -> {
                selected = null
                // Like closing the last desktop terminal window.
                host.onLastSelectedTerminalClosed()
            }
            is AfterClose.Tab -> {
                selected = null
                selectTerminal(next.index)
            }
        }
    }

    /** Reapply every tab's label (index-derived labels shift on close). */
    override fun onTitlesChanged() {
        val pane = terminal ?: return
        sessions().forEachIndexed { i, s -> bar.setLabel(i, pane.labelFor(s, i)) }
    }
}

/** What follows the selected terminal tab going away ([DistroHome.onSessionExited]). */
internal sealed interface AfterClose {
    object Apps : AfterClose
    object CloseApp : AfterClose
    data class Tab(val index: Int) : AfterClose
}

/**
 * The tab policy for the selected tab at [index] going away, [left]
 * terminal tabs remaining: a run started from the apps tab
 * ([backToApps]) returns there; otherwise the right neighbour, else the
 * left, and closing the last one closes the app.
 */
internal fun afterSelectedTabClosed(index: Int, left: Int, backToApps: Boolean): AfterClose = when {
    backToApps -> AfterClose.Apps
    left == 0 -> AfterClose.CloseApp
    else -> AfterClose.Tab(minOf(index, left - 1))
}
