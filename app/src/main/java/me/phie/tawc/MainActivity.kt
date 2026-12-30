package me.phie.tawc

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.android.material.floatingactionbutton.FloatingActionButton
import me.phie.tawc.install.DistroInfoActivity
import me.phie.tawc.install.DistroInfoView
import me.phie.tawc.install.InstallActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.apps.AppInstallRuns
import me.phie.tawc.apps.InstallAppsActivity
import me.phie.tawc.remote.RemoteAccessActivity
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.terminal.TerminalPane
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalTabBar
import me.phie.tawc.ui.DrawerScreen
import me.phie.tawc.ui.buildDrawerScreen
import me.phie.tawc.ui.fabLp
import me.phie.tawc.ui.paneTopRowHeightPx
import me.phie.tawc.ui.plainIconButton
import me.phie.tawc.ui.tawcButtonSizePx
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tawcFab
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp

/**
 * Home screen: one pane for the open distro ([OpenDistro]) —
 *
 * - intro with nothing installed,
 * - distro info ([DistroInfoView]) while it isn't READY,
 * - once it is, its [DistroHome]: a tab bar with the apps tab first,
 *   then terminal tabs, and a `+` FAB on the apps tab that unfolds
 *   Install apps, Upgrade packages, Add entry, Add website and Show hidden.
 *
 * Each pane supplies its own top row (≡, title or tabs, then settings,
 * remote access and distro info icons); the drawer switches the open
 * distro and starts a new install. The
 * compositor starts lazily when a user launches a rootfs command, so a
 * broken graphics backend doesn't keep the home screen from opening.
 * See notes/android.md "Home screen".
 */
class MainActivity : TawcActivity() {

    private val store by lazy { InstallationStore(this) }
    private val pad by lazy { (16 * resources.displayMetrics.density).toInt() }

    private lateinit var screen: DrawerScreen
    private lateinit var fab: FloatingActionButton

    /** Open distro as last rendered; menu/FAB actions read it. */
    private var open: Installation? = null

    private var pane: Pane? = null

    /** Drawer item id → install id, rebuilt on every [refresh]. */
    private val drawerIds = mutableMapOf<Int, String>()

    /** A terminal launch ([commandIntent]) waiting for its distro's home. */
    private var queuedCommand: Pair<String, TerminalPane.CommandTab>? = null

    /** Tab to reselect when the next home is built (recreation). */
    private var restoreTab: Int? = null

    private var defaultLightBars = true

    private val editEntry = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) (pane as? Pane.Home)?.home?.apps?.rescan()
    }

    private val askDefaultBrowser = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (pane as? Pane.Home)?.home?.apps?.reportDefaultBrowser() }

    private sealed interface Pane {
        val installId: String?
        val view: View

        class Intro(override val view: View) : Pane {
            override val installId: String? = null
        }

        class Info(override val installId: String, override val view: View, val info: DistroInfoView) : Pane

        class Home(val home: DistroHome) : Pane {
            override val installId: String get() = home.installId
            override val view: View get() = home.view
        }

        /** A locked distro before it is unlocked (notes/distro-lock.md). */
        class Locked(override val installId: String, override val view: View) : Pane
    }

    private val recentsBlur = RecentsBlur(this, { window.decorView as ViewGroup })

    /** A check or prompt of the lock is under way. */
    private var unlocking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()

        // Registered before the drawer's own callback so an open drawer
        // (added later, so consulted first) still closes on Back.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dial != null) {
                    closeSpeedDial()
                    return
                }
                val home = (pane as? Pane.Home)?.home
                if (home != null && home.selectedIndex == TerminalTabBar.APPS && home.apps.clearSearch()) {
                    return
                } else if (open != null) {
                    // Shells and tabs stay as they are.
                    moveTaskToBack(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        screen = buildDrawerScreen()
        screen.drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            // Terminal counts change without a refresh (a shell got
            // input or exited); re-read them as the drawer starts opening.
            override fun onDrawerStateChanged(newState: Int) {
                if (newState != DrawerLayout.STATE_IDLE && !screen.drawer.isDrawerOpen(screen.nav)) {
                    rebuildDrawerMenu(store.list(), open)
                }
            }

            override fun onDrawerOpened(drawerView: View) {
                getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(screen.drawer.windowToken, 0)
            }
        })
        defaultLightBars = WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars

        fab = tawcFab(R.drawable.ic_add, getString(R.string.home_more_actions)) { toggleSpeedDial() }
        fab.visibility = View.GONE
        screen.body.addView(fab, fabLp())

        screen.nav.addHeaderView(buildDrawerHeader())
        screen.nav.setNavigationItemSelectedListener { item ->
            val id = drawerIds[item.itemId]
            if (id != null) {
                if (id != open?.id) {
                    OpenDistro.set(id)
                    refresh()
                }
            } else if (item.itemId == DRAWER_INSTALL) {
                openInstall()
            }
            screen.drawer.closeDrawer(screen.nav)
            true
        }

        setContentView(screen.drawer)

        // A command launch (EntryLauncher) arrives as extras. Consumed
        // so same-process recreation doesn't respawn it — but
        // removeExtra can't reach the system's stored copy of the
        // task's base intent, which is redelivered pristine when the
        // task is reopened after process death. savedInstanceState
        // survives process death, so its presence means "restore, don't
        // re-run the command".
        if (savedInstanceState == null) {
            consumeCommand(intent)
        } else {
            restoreTab = savedInstanceState.getInt(STATE_TAB, TerminalTabBar.APPS)
        }
    }

    /** Left for a window that turns out to open beside it ([SplitScreen]). */
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode) recentsBlur.stillShown()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        (pane as? Pane.Home)?.let { outState.putInt(STATE_TAB, it.home.selectedIndex) }
    }

    /** Typing with nothing focused goes into the apps tab's search. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val home = (pane as? Pane.Home)?.home
        if (home != null && home.selectedIndex == TerminalTabBar.APPS && home.apps.onUnhandledKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (consumeCommand(intent)) refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        recentsBlur.topResumed(isTopResumedActivity)
    }

    /** Follows Remote access for the top row's icon while visible. */
    private var remoteWatch: Job? = null

    override fun onStart() {
        super.onStart()
        remoteWatch = lifecycleScope.launch { RemoteSession.state.collect { updateRemoteIcon() } }
    }

    /** A terminal needs no more than 60 Hz. */
    override fun usualRateIsEnough(): Boolean = onTerminal()

    private fun onTerminal(): Boolean =
        (pane as? Pane.Home)?.home?.let { it.selectedIndex != TerminalTabBar.APPS } == true

    override fun onStop() {
        super.onStop()
        remoteWatch?.cancel()
        remoteWatch = null
    }

    override fun onPause() {
        super.onPause()
        (pane as? Pane.Info)?.info?.stop()
        me.phie.tawc.sync.SyncEngine.homeHidden()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Shells outlive the activity: only a recents swipe
        // (SessionService.onTaskRemoved) or the notification's Exit
        // closes them.
        tearDown()
    }

    // On API 33+ foreground-service notifications (install progress, the
    // running compositor) are suppressed unless POST_NOTIFICATIONS is granted.
    // Best-effort: we don't act on the result, the install still runs either way.
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return
        ActivityCompat.requestPermissions(this, arrayOf(perm), REQUEST_NOTIFICATIONS)
    }

    // ---- panes -------------------------------------------------------------

    private enum class Kind { INTRO, INFO, LOCKED, HOME }

    /** Re-read installs and show the right pane; same pane → just resume it. */
    private fun refresh() {
        val installations = store.list()
        val inst = OpenDistro.resolve(installations)
        open = inst
        val display = WindowScale.of(inst?.display)
        displayRate.minRate = display.minRate
        OwnDisplayRate.ofOpenDistro = displayRate.minRate
        recentsBlur.enabled = display.blurRecents

        val kind = when {
            inst == null -> Kind.INTRO
            inst.state != Installation.State.READY -> Kind.INFO
            !DistroLock.allows(this, inst) -> Kind.LOCKED
            else -> Kind.HOME
        }
        // Whoever is in a locked distro stays in it until TAWC leaves the foreground.
        if (kind == Kind.HOME && inst!!.locked) DistroLock.grant(inst.id)
        // Recents keeps no picture of a locked distro's screen.
        recentsBlur.noPicture = inst?.locked == true

        // A terminal launch waits for its locked distro to open.
        val command = queuedCommand?.takeIf { (id, _) -> id == inst?.id }
        if (kind != Kind.LOCKED) queuedCommand = null
        val current = pane
        if (current != null && current.installId == inst?.id && kindOf(current) == kind) {
            when (current) {
                is Pane.Info -> current.info.render(inst!!)
                is Pane.Home -> current.home.onResume()
                is Pane.Intro, is Pane.Locked -> Unit
            }
        } else {
            tearDown()
            val next = buildPane(kind, inst)
            pane = next
            screen.body.addView(next.view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // The removed pane's focused view doesn't take the IME with it.
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(screen.drawer.windowToken, 0)
            if (next is Pane.Home) restoreTab?.let { next.home.selectTerminal(it) }
            if (next is Pane.Locked) unlock(inst!!)
        }
        if (kind != Kind.LOCKED) restoreTab = null
        (pane as? Pane.Home)?.home?.let { home -> command?.let { home.openTerminal(it.second) } }
        onSelectionChanged()
        rebuildDrawerMenu(installations, inst)
        if (kind == Kind.HOME) offerAppPicker(inst!!)
        if (kind == Kind.HOME) me.phie.tawc.sync.SyncEngine.homeShown(this, inst!!.id) else me.phie.tawc.sync.SyncEngine.homeHidden()
    }

    /** A new install's first home: the app picker, once (notes/app-installer.md). */
    private fun offerAppPicker(inst: Installation) {
        val pending = Settings.appPickerPending
        if (inst.id !in pending) return
        Settings.appPickerPending = pending - inst.id
        if (DistroRegistry.forInstallation(inst)?.appFamily == null || terminalMethod(inst) == null) return
        startActivity(InstallAppsActivity.intent(this, inst.id, firstRun = true))
    }

    private fun kindOf(p: Pane): Kind = when (p) {
        is Pane.Intro -> Kind.INTRO
        is Pane.Info -> Kind.INFO
        is Pane.Locked -> Kind.LOCKED
        is Pane.Home -> Kind.HOME
    }

    private fun buildPane(kind: Kind, inst: Installation?): Pane =
        when (kind) {
            Kind.INTRO -> Pane.Intro(buildIntro())
            Kind.INFO -> buildInfo(inst!!)
            Kind.LOCKED -> buildLocked(inst!!)
            Kind.HOME -> Pane.Home(
                DistroHome(this, inst!!, terminalMethod(inst), object : DistroHome.Host {
                    override fun openDrawer() = screen.openDrawer()
                    override fun openEditor(intent: Intent) = editEntry.launch(intent)
                    override fun askAndroidDefaultBrowser(request: Intent) = askDefaultBrowser.launch(request)
                    override fun onGridScrolled(down: Boolean) {
                        if (!fabWanted) return
                        if (down) fab.hide() else fab.show()
                    }
                    override fun onSelectionChanged() = this@MainActivity.onSelectionChanged()
                }).also { home ->
                    addTopActions(inst) { icon, description, onClick ->
                        val button = home.addAction(icon, description, onClick)
                        val highlight: (Boolean) -> Unit = { on -> home.setHighlighted(button, on) }
                        highlight
                    }
                },
            )
        }

    private fun tearDown() {
        closeSpeedDial()
        val current = pane ?: return
        pane = null
        when (current) {
            is Pane.Home -> current.home.destroy()
            is Pane.Info -> current.info.stop()
            is Pane.Intro, is Pane.Locked -> Unit
        }
        screen.body.removeView(current.view)
    }

    /** The install's method if it can host the terminal: READY and
     *  tawcroot (chroot spawns via su, proot is dev-only). */
    private fun terminalMethod(inst: Installation?): TawcrootMethod? {
        if (inst == null || inst.state != Installation.State.READY || inst.method != TawcrootMethod.KEY) return null
        return InstallationMethod.forKey(this, inst.method) as? TawcrootMethod
    }

    private fun onSelectionChanged() {
        styleBars()
        updateFab()
        displayRate.look()
    }

    /**
     * The home's tab bar continues into the status band; the nav band
     * is black under a terminal, else the window's own. Light nav icons
     * under a terminal.
     */
    private fun styleBars() {
        val home = (pane as? Pane.Home)?.home
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val terminal = onTerminal()
        screen.root.background = home?.let {
            SystemBands(screen.root, it.barColor, if (terminal) Color.BLACK else getColor(R.color.tawc_window_bg))
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = defaultLightBars && !night
            isAppearanceLightNavigationBars = !terminal && defaultLightBars && !night
        }
    }

    // ---- FAB and its + menu --------------------------------------------------

    /** On the apps tab of a home. */
    private var fabWanted = false

    private fun updateFab() {
        val home = (pane as? Pane.Home)?.home
        fabWanted = home != null && home.selectedIndex == TerminalTabBar.APPS
        if (fabWanted) fab.show() else fab.visibility = View.GONE
        if (!fabWanted) closeSpeedDial()
    }

    /** The unfolded + menu (scrim and its rows), or null. */
    private var dial: View? = null

    private class DialItem(val icon: Int, val label: CharSequence, val action: () -> Unit)

    private fun toggleSpeedDial() {
        if (dial != null) closeSpeedDial() else openSpeedDial()
    }

    /** Rows above the FAB over a scrim; a tap on the scrim folds it. */
    private fun openSpeedDial() {
        val home = (pane as? Pane.Home)?.home ?: return
        val inst = open ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(SCRIM)
            isClickable = true
            setOnClickListener { closeSpeedDial() }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        for (item in speedDialItems(home, inst)) {
            column.addView(dialRow(item), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also {
                it.gravity = Gravity.END
                it.bottomMargin = dp(12)
            })
        }
        // Mini FABs (40dp) centred over the 56dp FAB, rows above it.
        overlay.addView(column, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also {
            it.gravity = Gravity.BOTTOM or Gravity.END
            it.marginEnd = dp(16 + 8)
            it.bottomMargin = dp(16 + 56 + 12)
        })
        screen.body.addView(overlay, screen.body.indexOfChild(fab), FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        fab.setImageResource(R.drawable.ic_close)
        dial = overlay
    }

    private fun closeSpeedDial() {
        val d = dial ?: return
        dial = null
        screen.body.removeView(d)
        fab.setImageResource(R.drawable.ic_add)
    }

    private fun dialRow(item: DialItem): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val run = {
            closeSpeedDial()
            item.action()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = tawcCard().apply {
            radius = dp(8).toFloat()
            cardElevation = dp(2).toFloat()
            isClickable = true
            setOnClickListener { run() }
            addView(TextView(this@MainActivity).apply {
                text = item.label
                textSize = 15f
                setPadding(dp(12), dp(6), dp(12), dp(6))
            })
        }
        row.addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = dp(16) })
        row.addView(FloatingActionButton(this).apply {
            size = FloatingActionButton.SIZE_MINI
            setImageResource(item.icon)
            contentDescription = item.label
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.tawc_card_bg))
            imageTintList = ColorStateList.valueOf(TextView(this@MainActivity).currentTextColor)
            setOnClickListener { run() }
        })
        return row
    }

    /** Install apps and Upgrade packages need a terminal; Show hidden only with hidden entries. */
    private fun speedDialItems(home: DistroHome, inst: Installation): List<DialItem> = buildList {
        val distro = DistroRegistry.forInstallation(inst)
        val terminal = home.canOpenTerminal
        if (terminal && distro?.appFamily != null) {
            add(DialItem(R.drawable.ic_install_apps, getString(R.string.install_apps_title)) { openInstallApps(home, inst) })
        }
        if (terminal && distro != null) {
            add(DialItem(R.drawable.ic_update, getString(R.string.builtin_update)) {
                home.openTerminal(TerminalPane.CommandTab(distro.upgradeCommand, getString(R.string.builtin_update), backToApps = true))
            })
        }
        add(DialItem(R.drawable.ic_add_entry, getString(R.string.builtin_add_entry)) { home.apps.addEntry() })
        add(DialItem(R.drawable.ic_add_website, getString(R.string.web_title_new)) { home.apps.addWebsite() })
        if (terminal) add(DialItem(R.drawable.ic_add_ssh, getString(R.string.ssh_title_new)) { home.apps.addSsh() })
        if (home.apps.showingHidden) {
            add(DialItem(R.drawable.ic_visibility_off, getString(R.string.launcher_menu_hide_hidden)) {
                home.apps.showingHidden = false
            })
        } else if (home.apps.hiddenEntries > 0) {
            add(DialItem(R.drawable.ic_visibility, getString(R.string.launcher_menu_show_hidden, home.apps.hiddenEntries)) {
                home.apps.showingHidden = true
            })
        }
    }

    /** The picker, or the install already running in this distro. */
    private fun openInstallApps(home: DistroHome, inst: Installation) {
        val running = AppInstallRuns.running(inst.id)
        if (running != null && home.selectSession(running)) return
        startActivity(InstallAppsActivity.intent(this, inst.id))
    }

    // ---- top row icons -------------------------------------------------------

    /** The shown pane's remote access icon: (distro, highlight). */
    private var remoteIcon: Pair<String, (Boolean) -> Unit>? = null

    /** Accent while Remote access runs for that distro. */
    private fun updateRemoteIcon() {
        val (id, highlight) = remoteIcon ?: return
        val state = RemoteSession.state.value
        highlight(state.running && state.distroId == id)
    }

    /**
     * Settings, then (for [inst]) remote access when it can run there
     * and distro info, through [add], which returns the icon's
     * highlight switch.
     */
    private fun addTopActions(
        inst: Installation?,
        add: (icon: Int, description: CharSequence, onClick: () -> Unit) -> (Boolean) -> Unit,
    ) {
        add(R.drawable.ic_settings_gear, getString(R.string.title_settings)) { openSettings(inst) }
        remoteIcon = null
        if (inst != null && terminalMethod(inst) != null) {
            remoteIcon = inst.id to add(R.drawable.ic_remote, getString(R.string.action_remote_access)) { openRemote(inst) }
        }
        if (inst != null) add(R.drawable.ic_info, getString(R.string.title_distro_info)) { openDistroInfo(inst) }
        updateRemoteIcon()
    }

    private fun openSettings(inst: Installation?) {
        val intent = Intent(this, SettingsActivity::class.java)
        if (inst != null) intent.putExtra(SettingsActivity.EXTRA_ID, inst.id)
        startActivity(intent)
    }

    private fun openRemote(inst: Installation) {
        startActivity(Intent(this, RemoteAccessActivity::class.java).putExtra(RemoteAccessActivity.EXTRA_ID, inst.id))
    }

    private fun openDistroInfo(inst: Installation) {
        startActivity(Intent(this, DistroInfoActivity::class.java).putExtra(DistroInfoActivity.EXTRA_ID, inst.id))
    }

    /** A drawer row's ⋮: Settings, Remote access and Distro info for [inst]. */
    private fun addDistroItems(menu: Menu, inst: Installation) {
        menu.item(ORDER_SETTINGS, R.string.title_settings) { openSettings(inst) }
        // Same gate as the terminal: the agent spawns through tawcroot.
        if (terminalMethod(inst) != null) {
            menu.item(ORDER_DISTRO, R.string.action_remote_access) { openRemote(inst) }
        }
        menu.item(ORDER_INFO, R.string.title_distro_info) { openDistroInfo(inst) }
    }

    private fun Menu.item(order: Int, title: Int, onClick: () -> Unit): MenuItem =
        add(Menu.NONE, Menu.NONE, order, title).setOnMenuItemClickListener { onClick(); true }

    // ---- intro / info panes ------------------------------------------------

    /** `[≡] <title> [icons]`, the same height as the terminal's tab row. */
    private fun plainTopRow(title: CharSequence, inst: Installation?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad / 4, 0, pad / 4, 0)
        }
        val button = tawcButtonSizePx()
        row.addView(
            plainIconButton(R.drawable.ic_menu, getString(R.string.action_open_drawer)) { screen.openDrawer() },
            LinearLayout.LayoutParams(button, button),
        )
        row.addView(TextView(this).apply {
            text = title
            textSize = 20f
            isSingleLine = true
            setPadding(pad / 2, 0, pad / 2, 0)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addTopActions(inst) { icon, description, onClick ->
            val b = plainIconButton(icon, description) { onClick() }
            row.addView(b, LinearLayout.LayoutParams(button, button))
            val normal = b.iconTint
            val highlight: (Boolean) -> Unit = { on ->
                b.iconTint = if (on) ColorStateList.valueOf(getColor(R.color.tawc_accent)) else normal
            }
            highlight
        }
        return row
    }

    private fun paneColumn(title: CharSequence, inst: Installation?): Pair<LinearLayout, LinearLayout> {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(plainTopRow(title, inst), LinearLayout.LayoutParams(MATCH_PARENT, paneTopRowHeightPx()))
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        column.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return column to content
    }

    private fun buildIntro(): View {
        val (column, content) = paneColumn(getString(R.string.app_name), null)
        content.gravity = Gravity.CENTER
        val logo = (96 * resources.displayMetrics.density).toInt()
        content.addView(ImageView(this).apply { setImageResource(R.drawable.ic_tawc_logo) },
            LinearLayout.LayoutParams(logo, logo).also { it.bottomMargin = pad })
        content.addView(TextView(this).apply {
            text = getString(R.string.home_intro_blurb)
            textSize = 16f
            alpha = 0.75f
            gravity = Gravity.CENTER_HORIZONTAL
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad * 3 / 2))
        val install = tonalButton(getString(R.string.title_install_distro)) { openInstall() }
        install.backgroundTintList = ColorStateList.valueOf(getColor(R.color.tawc_accent))
        content.addView(install, verticalLp(WRAP_CONTENT, WRAP_CONTENT))
        return column
    }

    private fun buildInfo(inst: Installation): Pane.Info {
        val (column, content) = paneColumn(DistroRegistry.displayLabel(inst), inst)
        val info = DistroInfoView(this)
        content.addView(info.view, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        info.render(inst)
        return Pane.Info(inst.id, column, info)
    }

    /** A locked distro's pane: its name, a lock and Unlock (notes/distro-lock.md). */
    private fun buildLocked(inst: Installation): Pane.Locked {
        val (column, content) = paneColumn(DistroRegistry.displayLabel(inst), inst)
        content.gravity = Gravity.CENTER
        val message = TextView(this).apply {
            text = getString(R.string.lock_pane_message)
            textSize = 16f
            alpha = 0.75f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val icon = (64 * resources.displayMetrics.density).toInt()
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_lock)
            imageTintList = ColorStateList.valueOf(message.currentTextColor)
            alpha = 0.75f
        }, LinearLayout.LayoutParams(icon, icon).also { it.bottomMargin = pad })
        content.addView(message, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad * 3 / 2))
        val button = tonalButton(getString(R.string.lock_unlock)) { unlock(inst) }
        button.backgroundTintList = ColorStateList.valueOf(getColor(R.color.tawc_accent))
        content.addView(button, verticalLp(WRAP_CONTENT, WRAP_CONTENT))
        return Pane.Locked(inst.id, column)
    }

    /** Opens [inst] if a program of it runs, else asks; either way only
     *  while its locked pane is still the one shown. */
    private fun unlock(inst: Installation) {
        if (unlocking) return
        unlocking = true
        lifecycleScope.launch {
            val running = withContext(Dispatchers.IO) { DistroLock.hasPrograms(applicationContext, inst) }
            if (running || (pane as? Pane.Locked)?.installId != inst.id) {
                unlocking = false
                if (running) {
                    DistroLock.grant(inst.id)
                    refresh()
                }
                return@launch
            }
            val title = getString(R.string.lock_prompt_title, DistroRegistry.displayLabel(inst))
            DistroLock.authenticate(this@MainActivity, title) { ok ->
                unlocking = false
                if (ok) {
                    DistroLock.grant(inst.id)
                    if (!isFinishing && !isDestroyed) refresh()
                }
            }
        }
    }

    // ---- drawer --------------------------------------------------------------

    private fun buildDrawerHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad * 3 / 2, pad, pad)
        }
        // NavigationView leaves a header's status-bar inset to the header.
        ViewCompat.setOnApplyWindowInsetsListener(row) { v, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top
            v.setPadding(pad, top + pad * 3 / 2, pad, pad)
            insets
        }
        val iconSize = (40 * resources.displayMetrics.density).toInt()
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_tawc_logo)
        }, LinearLayout.LayoutParams(iconSize, iconSize).also { it.marginEnd = pad / 2 })
        row.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextAppearance(R.style.TextAppearance_Tawc_HomeTitle)
        })
        return row
    }

    private fun rebuildDrawerMenu(installations: List<Installation>, inst: Installation?) {
        val menu = screen.nav.menu
        menu.clear()
        drawerIds.clear()
        installations.forEachIndexed { i, it ->
            val itemId = DRAWER_FIRST_DISTRO + i
            drawerIds[itemId] = it.id
            var title = DistroRegistry.displayLabel(it)
            stateLine(it.state)?.let { s -> title = getString(R.string.home_drawer_item_state, title, s) }
            // Shells left running in another distro stay findable.
            val shells = TerminalSessions.list(it.id).size
            if (shells > 0) {
                val count = resources.getQuantityString(R.plurals.session_terminals, shells, shells)
                title = getString(R.string.home_drawer_item_state, title, count)
            }
            menu.add(DRAWER_GROUP_DISTROS, itemId, i, title).apply {
                // Also lines the labels up with Install's + icon.
                setIcon(R.drawable.ic_linux_logo)
                isCheckable = true
                isChecked = it.id == inst?.id
                actionView = drawerRowMenuButton(it)
            }
        }
        menu.setGroupCheckable(DRAWER_GROUP_DISTROS, true, true)
        // Same group: NavigationView draws a divider between groups.
        // Added after setGroupCheckable, so it isn't checkable.
        menu.add(DRAWER_GROUP_DISTROS, DRAWER_INSTALL, installations.size, R.string.action_install_new_distro)
            .setIcon(R.drawable.ic_add)
            // NavigationView recycles row views and only ever replaces
            // an action view, never clears one: without an explicit
            // empty one, this row keeps the ⋮ of the distro row it was
            // when the list shrinks.
            .setActionView(View(this).apply { layoutParams = ViewGroup.LayoutParams(0, 0) })
    }

    /** Trailing ⋮ on a drawer row: [inst]'s items without switching to it. */
    private fun drawerRowMenuButton(inst: Installation): View {
        lateinit var button: View
        button = plainIconButton(R.drawable.ic_more_vert, getString(R.string.home_menu_description), iconSizeDp = 21) {
            val popup = PopupMenu(ContextThemeWrapper(this, R.style.ThemeOverlay_Tawc_Surfaces), button)
            addDistroItems(popup.menu, inst)
            popup.setOnMenuItemClickListener { screen.drawer.closeDrawer(screen.nav); false }
            popup.show()
        }
        val size = tawcButtonSizePx()
        button.layoutParams = LinearLayout.LayoutParams(size, size)
        return button
    }

    private fun openInstall() {
        startActivity(Intent(this, InstallActivity::class.java))
    }

    /** State marker; null for READY (no marker). */
    private fun stateLine(state: Installation.State): String? =
        when (state) {
            Installation.State.READY -> null
            Installation.State.INSTALLING -> getString(R.string.install_state_installing)
            Installation.State.UNINSTALLING -> getString(R.string.install_state_uninstalling)
            Installation.State.FAILED -> getString(R.string.install_state_failed)
            Installation.State.CORRUPT -> getString(R.string.install_state_corrupt)
        }

    // ---- intents ---------------------------------------------------------------

    /**
     * Take a terminal launch ([commandIntent]; [openIntent] has none) off
     * [intent]: open that distro and queue the new tab for the next [refresh]. The extras
     * are removed so a retained intent can't respawn it. Returns
     * whether there was one.
     */
    private fun consumeCommand(intent: Intent?): Boolean {
        val id = intent?.getStringExtra(EXTRA_DISTRO) ?: return false
        // Other apps can start this exported activity; only the
        // non-exported alias may carry a command.
        if (intent.component?.className != COMMAND_ALIAS) return false
        val justOpen = intent.getBooleanExtra(EXTRA_JUST_OPEN, false)
        val exec = intent.getStringExtra(EXTRA_COMMAND)
        val label = intent.getStringExtra(EXTRA_LABEL)
        val graphics = GraphicsBackend.fromKeyOrNull(intent.getStringExtra(EXTRA_GRAPHICS))
        val appsRun = intent.getBooleanExtra(EXTRA_APPS_RUN, false)
        intent.removeExtra(EXTRA_APPS_RUN)
        intent.removeExtra(EXTRA_COMMAND)
        intent.removeExtra(EXTRA_LABEL)
        intent.removeExtra(EXTRA_GRAPHICS)
        intent.removeExtra(EXTRA_DISTRO)
        if (!Installation.isValidId(id)) return false
        OpenDistro.set(id)
        if (justOpen) return true
        // An Install apps run comes from the picker, so from the apps tab.
        queuedCommand = id to TerminalPane.CommandTab(exec, label, graphics, appsRun, backToApps = appsRun)
        return true
    }

    // ---- debug broker hooks ------------------------------------------------

    /**
     * Debug broker `home-tab`: show [installId]'s (or the open
     * distro's) home on [tab] — [TerminalTabBar.APPS], a terminal tab
     * index, or [DEV_NEW_TAB]. False when that tab doesn't exist.
     */
    internal fun showTabForDev(tab: Int, installId: String?): Boolean {
        if (installId != null && installId != open?.id) OpenDistro.set(installId)
        refresh()
        val home = (pane as? Pane.Home)?.home ?: return tab == TerminalTabBar.APPS
        return when (tab) {
            TerminalTabBar.APPS -> { home.selectApps(); true }
            DEV_NEW_TAB -> home.canOpenTerminal.also { if (it) home.openTerminal() }
            else -> home.selectTerminal(tab)
        }
    }

    /** Debug broker `terminal-state`: selected tab of [installId]'s
     *  home, null when it isn't showing. */
    internal fun selectedTabForDev(installId: String): Int? =
        (pane as? Pane.Home)?.home?.takeIf { it.installId == installId }?.selectedIndex

    companion object {
        /** Non-exported manifest alias command launches must target
         *  ([commandIntent]). */
        private const val COMMAND_ALIAS = "me.phie.tawc.CommandLaunch"

        /** Open a new terminal tab for [installId] running [exec] (null:
         *  a plain shell), named [label]. */
        fun commandIntent(
            context: Context,
            installId: String,
            exec: String?,
            label: String?,
            graphics: GraphicsBackend? = null,
        ): Intent =
            Intent().setClassName(context, COMMAND_ALIAS)
                .putExtra(EXTRA_DISTRO, installId)
                .putExtra(EXTRA_COMMAND, exec)
                .putExtra(EXTRA_LABEL, label)
                .putExtra(EXTRA_GRAPHICS, graphics?.key)

        /** Open [installId]'s home on its last pane. */
        fun openIntent(context: Context, installId: String): Intent =
            Intent().setClassName(context, COMMAND_ALIAS)
                .putExtra(EXTRA_DISTRO, installId)
                .putExtra(EXTRA_JUST_OPEN, true)

        private const val EXTRA_JUST_OPEN = "just_open"

        /** Install id of a terminal launch. */
        const val EXTRA_DISTRO = "distro"

        /** Shell fragment to run in the new terminal tab (a launcher
         *  entry's Exec line; same trust level as EntryLauncher's own
         *  concatenation); absent for a plain shell. */
        const val EXTRA_COMMAND = "command"

        /** Tab label for an [EXTRA_COMMAND] session (the entry name). */
        const val EXTRA_LABEL = "label"

        /** [GraphicsBackend.key] for an [EXTRA_COMMAND] session (a
         *  launcher entry's override); absent = the global setting. */
        const val EXTRA_GRAPHICS = "graphics"

        /** The [EXTRA_COMMAND] session is an Install apps run ([AppInstallRuns]). */
        const val EXTRA_APPS_RUN = "apps_run"

        /** [showTabForDev]: open a new terminal tab. */
        internal const val DEV_NEW_TAB = -2

        private const val STATE_TAB = "home_tab"

        private const val REQUEST_NOTIFICATIONS = 1

        // Drawer row ⋮ order: Settings, Remote access, Distro info.
        private const val ORDER_SETTINGS = 1
        private const val ORDER_DISTRO = 2
        private const val ORDER_INFO = 4

        /** Behind the unfolded + menu. */
        private const val SCRIM = 0x66000000

        private const val DRAWER_GROUP_DISTROS = 1
        private const val DRAWER_INSTALL = 1
        private const val DRAWER_FIRST_DISTRO = 100
    }
}

/**
 * Background for the home root's system-bar padding: [top] (status
 * band) over [bottom] (nav band, side bands, and anything the content
 * leaves uncovered).
 */
private class SystemBands(private val root: View, private val top: Int, private val bottom: Int) : Drawable() {
    private val paint = Paint()

    override fun draw(canvas: Canvas) {
        canvas.drawColor(bottom)
        paint.color = top
        canvas.drawRect(
            bounds.left.toFloat(), bounds.top.toFloat(),
            bounds.right.toFloat(), (bounds.top + root.paddingTop).toFloat(), paint,
        )
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
