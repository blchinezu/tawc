package me.phie.tawc

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.OpenApps
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.RunPage
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.pages.HomeBar
import me.phie.tawc.pages.InstallAppsPage
import me.phie.tawc.pages.Nav
import me.phie.tawc.pages.Place
import me.phie.tawc.pages.Route
import me.phie.tawc.pages.fitWindow
import me.phie.tawc.pages.isTerminalReady
import me.phie.tawc.pages.makePage
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ThemeMode
import me.phie.tawc.ui.dp
import me.phie.tawc.update.Updates

/**
 * TAWC's home (notes/home.md): the four places [Place], with the bar or rail
 * that switches between them, and the pages opened from them. As long as there
 * is no distro it is the page that installs one.
 *
 * The compositor starts when a program does, so a broken graphics driver
 * doesn't keep the home from opening.
 */
class MainActivity : TawcActivity() {
    private lateinit var root: FrameLayout
    private lateinit var nav: Nav
    private lateinit var bar: HomeBar

    /** Instead of all that while there is no distro. */
    private var first: Nav? = null
    private var resumed = false

    private val recentsBlur = RecentsBlur(this, { window.decorView as ViewGroup })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // What Android shows while TAWC starts next time.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setSplashScreenTheme(if (ThemeMode.isBlack(this)) R.style.Theme_Tawc_BlackStart else android.content.res.Resources.ID_NULL)
        }
        askForNotifications()
        root = FrameLayout(this)
        setContentView(root)
        fitWindow(root)
        nav = Nav(this, places = true, ::makePage)
        nav.usual = { place ->
            when (place) {
                Place.DISTROS -> OpenDistro.resolve(Distros.now(this))?.let { Route.distro(it.id) }
                Place.SETTINGS -> Route.run(Level.Everywhere, RunPage.DISPLAY)
                else -> null
            }
        }
        nav.onChanged = ::showBar
        nav.restore(savedInstanceState)
        // Android gives a task it reopens the intent it was started with
        // again; with a saved state that was followed already.
        if (savedInstanceState == null) follow(intent)
        lay()
        onBackPressedDispatcher.addCallback(this) {
            val f = first
            if (f != null) {
                if (!f.onBack()) moveTaskToBack(true)
            } else if (!nav.onBack()) {
                moveTaskToBack(true)
            }
        }
        lifecycleScope.launch { Distros.all.collect { refresh() } }
        lifecycleScope.launch { OpenDistro.changed.collect { refresh() } }
        lifecycleScope.launch {
            combine(OpenApps.all, Runs.all) { windows, runs -> windows.size + runs.count { it.isRunning } }.distinctUntilChanged().collect { bar.running = it }
        }
    }

    // ---- what is shown ------------------------------------------------------

    private var laidWide: Boolean? = null

    /** The bar below the pages, or the rail beside them. */
    private fun lay() {
        if (laidWide == nav.wide) return
        laidWide = nav.wide
        root.removeAllViews()
        (nav.root.parent as? ViewGroup)?.removeView(nav.root)
        val running = if (::bar.isInitialized) bar.running else 0
        bar = HomeBar(this, nav.wide) { nav.go(it) }
        bar.running = running
        root.addView(LinearLayout(this).apply {
            if (nav.wide) {
                orientation = LinearLayout.HORIZONTAL
                addView(bar, LinearLayout.LayoutParams(dp(104), MATCH_PARENT))
                addView(nav.root, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            } else {
                orientation = LinearLayout.VERTICAL
                addView(nav.root, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        showBar()
    }

    private fun showBar() {
        if (!::bar.isInitialized) return
        bar.select(nav.ways.place)
        bar.visibility = if (nav.wide || nav.atPlace) android.view.View.VISIBLE else android.view.View.GONE
        displayRate.look()
    }

    /** Distros came or went, another one is open, or TAWC came in front. */
    private fun refresh() {
        if (isFinishing || isDestroyed) return
        val all = Distros.now(this)
        val inst = OpenDistro.resolve(all)
        if ((inst == null) != (first != null) || laidWide == null) showFirst(inst == null)
        else if (inst != null) nav.dropAll { it.distro.let { id -> id != null && all.none { d -> d.id == id } } }
        val display = WindowScale.of(inst?.display)
        displayRate.minRate = display.minRate
        OwnDisplayRate.ofOpenDistro = displayRate.minRate
        recentsBlur.enabled = display.blurRecents
        // Recents keeps no picture of a locked distro's screen.
        recentsBlur.noPicture = inst?.locked == true
        val usable = inst != null && inst.state == Installation.State.READY && DistroLock.allows(this, inst)
        if (!resumed) return
        if (usable) {
            welcome(inst!!)
            SyncEngine.homeShown(this, inst.id)
        } else {
            SyncEngine.homeHidden()
        }
    }

    /** [on]: there is no distro, so all there is to do is install one. */
    private fun showFirst(on: Boolean) {
        first?.let {
            root.removeView(it.root)
            it.destroy()
        }
        first = null
        if (on) {
            nav.pause()
            root.removeAllViews()
            laidWide = null
            first = Nav(this, places = false, ::makePage).also {
                it.firstHasBack = false
                it.ways.stack.add(Route(Route.Kind.SETUP))
                root.addView(it.root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                it.render()
                if (resumed) it.resume()
            }
        } else {
            lay()
            nav.render()
            if (resumed) nav.resume()
        }
    }

    /** A new distro's first time in front: the catalog, once (notes/app-installer.md). */
    private fun welcome(inst: Installation) {
        val pending = Settings.appPickerPending
        if (inst.id !in pending) return
        Settings.appPickerPending = pending - inst.id
        if (DistroRegistry.forInstallation(inst)?.appFamily == null || !isTerminalReady(inst)) return
        nav.open(Route(Route.Kind.INSTALL_APPS, inst.id, InstallAppsPage.WELCOME), null)
    }

    // ---- the activity -------------------------------------------------------

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        follow(intent)
    }

    override fun onStart() {
        super.onStart()
        Updates.onHome()
        Updates.takeInstalled()?.let { Toast.makeText(this, getString(R.string.apk_installed, "TAWC $it"), Toast.LENGTH_LONG).show() }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refresh()
        (first ?: nav).resume()
    }

    override fun onPause() {
        resumed = false
        first?.pause()
        nav.pause()
        SyncEngine.homeHidden()
        super.onPause()
    }

    override fun onDestroy() {
        first?.destroy()
        nav.destroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        nav.save(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        nav.sizeChanged()
        if (first == null) lay()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        recentsBlur.topResumed(isTopResumedActivity)
    }

    /** Left for a window that turns out to open beside it ([SplitScreen]). */
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode) recentsBlur.stillShown()
    }

    /** Output that runs by needs no more than 60 Hz. */
    override fun usualRateIsEnough(): Boolean = ::nav.isInitialized && first == null && nav.current?.route?.kind == Route.Kind.LOG

    /** Typing with nothing focused searches. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        (first ?: nav).current?.onKey(event) == true || super.onKeyDown(keyCode, event)

    /** Without it the notifications of installs and of what runs don't show; they go on either way. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) ActivityCompat.requestPermissions(this, arrayOf(permission), ASK_NOTIFICATIONS)
    }

    // ---- intents ------------------------------------------------------------

    /**
     * Goes where [pageIntent] or [openIntent] says. Other apps can start this
     * activity, so only the alias that isn't exported may say anything.
     */
    private fun follow(intent: Intent?) {
        if (intent?.component?.className != ALIAS) return
        val id = intent.getStringExtra(EXTRA_DISTRO)
        val route = Route.decode(intent.getStringExtra(EXTRA_ROUTE))
        // Kept by Android and given again otherwise.
        intent.removeExtra(EXTRA_DISTRO)
        intent.removeExtra(EXTRA_ROUTE)
        if (id != null && Installation.isValidId(id)) OpenDistro.set(id)
        if (route != null) nav.show(route) else if (id != null) nav.show(Route.of(Place.APPS))
    }

    /** What the home shows, for tests: the place and the page on top. */
    internal fun stateForDev(): Pair<Place, Route> = nav.ways.place to nav.ways.top

    internal fun showForDev(route: Route) = nav.show(route)

    companion object {
        private const val ALIAS = "me.phie.tawc.CommandLaunch"
        private const val EXTRA_DISTRO = "distro"
        private const val EXTRA_ROUTE = "route"
        private const val ASK_NOTIFICATIONS = 1

        /** The home with the apps of [installId]. */
        fun openIntent(context: Context, installId: String): Intent = Intent().setClassName(context, ALIAS).putExtra(EXTRA_DISTRO, installId)

        /** The home on [route]. */
        fun pageIntent(context: Context, route: Route): Intent = Intent().setClassName(context, ALIAS).putExtra(EXTRA_ROUTE, route.encode())
    }
}
