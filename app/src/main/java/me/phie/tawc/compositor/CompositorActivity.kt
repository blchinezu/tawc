package me.phie.tawc.compositor

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.core.graphics.Insets
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.DeskFullscreen
import me.phie.tawc.KeyboardAndMouse
import me.phie.tawc.RecentsBlur
import me.phie.tawc.RefreshRate
import me.phie.tawc.Screen
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.panelMhz
import me.phie.tawc.preferDisplayRate
import me.phie.tawc.ratesMhz
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.KeyCombo
import me.phie.tawc.shortcuts.ShortcutKeys
import me.phie.tawc.shortcuts.WindowTarget
import me.phie.tawc.shownOn
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.gamepad.Gamepads
import me.phie.tawc.keepsScreenOn
import me.phie.tawc.keepass.KeePassWindow
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.IconLoader
import me.phie.tawc.launcher.Launch
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.launcher.LaunchState
import me.phie.tawc.launcher.KeyboardButtonMode
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockCover
import me.phie.tawc.launcher.StartFullscreen
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.syncthing.SyncthingPage
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hosts the Rust Wayland compositor on a SurfaceView. All interaction
 * with the native compositor (surface lifecycle, touch, IME) lives in
 * this package.
 *
 * The Activity binds to [CompositorService] (which owns the compositor
 * thread + Wayland socket) and forwards its `SurfaceView` lifecycle and
 * input events to native, tagged with its `activityId`. The id comes
 * from `intent.data?.lastPathSegment` of a `tawc://activity/<id>` URI.
 * Two paths launch it, both with [windowIntent]: the `spawnActivity`
 * reverse-JNI call from the compositor's policy, and a launcher tap, which
 * shows a [LaunchSplash] until the program's window maps into this host.
 */
class CompositorActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var rootView: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private var scale = WindowScale.DEFAULT
    /** The display it is on, which decides what [scale] comes to. */
    private lateinit var screen: Screen
    /** What the compositor was last told of the two. */
    private var shownScale = 0f to 1f

    /** Last mouse button mask seen from a mouse-source MotionEvent. Android
     *  reports a bitmask rather than per-button actions, so press/release
     *  events come from diffing this. */
    private var mouseButtonState = 0
    /** A client holds a pointer lock on this window (pointer_capture.rs):
     *  capture the mouse while the window has focus. */
    private var captureWanted = false
    /** Ctrl+Alt gave the mouse back; a click in the window takes it again. */
    private var captureReleasedByUser = false
    private val keyboardGate = KeyboardGate()
    /** Finger moves inside Android's touch slop are held back. */
    private val touchSlop by lazy { TouchSlop(ViewConfiguration.get(this).scaledTouchSlop.toFloat()) }
    /** Where the gesture in progress went down, while it can still be a tap. */
    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapCandidate = false
    private val tapSettledRunnable = Runnable {
        val out = NativeBridge.imeOutput
        if (initialized) {
            val settled = keyboardGate.tapSettled()
            if (out.waitsForTap && hasWindowFocus()) when (settled) {
                KeyboardGate.Settled.SHOW -> out.showSoftInput(surfaceView)
                KeyboardGate.Settled.HIDE -> out.hideSoftInput(surfaceView)
                KeyboardGate.Settled.NOTHING -> Unit
            }
        }
    }

    /** Ends a touchpad scroll gesture with an `axis_stop` frame. */
    private val scrollStopRunnable = Runnable {
        NativeBridge.nativeOnPointerEvent(
            activityId, POINTER_KIND_AXIS, 0f, 0f,
            0, false, 0f, 0f, true, true, SystemClock.uptimeMillis(),
        )
    }
    /** Set in onCreate from intent.data (a `tawc://activity/<id>` URI). */
    private lateinit var activityId: String
    /** Set when this task was opened by a launcher tap ([windowIntent]). */
    private var launchId: String? = null
    private var launchSplash: LaunchSplash? = null
    /** False until onCreate finished its full setup — guards onDestroy
     *  cleanup against the early-return path when intent.data is missing. */
    private var initialized = false
    private var compositorFullscreen = false
    /** The launch's entry hides Android's bars ([StartFullscreen.BARS]),
     *  whatever the compositor's fullscreen state. */
    private var hideBars = false
    /** What a keyboard and mouse make of it. */
    private lateinit var desk: DeskFullscreen.Window
    /** The compositor didn't run yet when [setFullscreen] told it. */
    private var fullscreenOwed = false
    private val metadataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var taskMetadataVersion = 0
    /** Name and icon file Android's recent apps have for this window. */
    private var taskLook: Pair<String, String>? = null
    /** The same from [windowApp]'s entry, once it was edited ([followLook]). */
    private var editedLook: Pair<String, String>? = null
    /** The app in this window (install id, entry id), for its "Keep screen
     *  on" option; null while no window of it is up, or it is unknown. */
    private val windowApp = MutableStateFlow<Pair<String, String>?>(null)

    /** [windowApp] from the launch on, and until the end. */
    private var openedFor: Pair<String, String>? = null
    /** Its distro, also when the app is unknown; else empty. */
    private val windowDistro = MutableStateFlow("")
    /** [windowApp], while the window says by itself that it is the entry's:
     *  the browser knows it as this website's, and finds it again. */
    private val windowSite = MutableStateFlow<Pair<String, String>?>(null)
    /** [started], to follow. */
    private val onScreen = MutableStateFlow(false)

    /** The splash and its log are in the Activity's own window. */
    private val recentsBlur = RecentsBlur(this, { rootView }, { surfaceView.takeIf { launchSplash?.active != true } })

    /** Those of other programs ([GlobalShortcuts]). */
    private val shortcutKeys = ShortcutKeys { windowDistro.value.takeIf { it.isNotEmpty() }?.let { WindowTarget(activityId, it) } }

    private lateinit var lockCover: LockCover
    private lateinit var keePass: KeePassWindow

    /** The floating keyboard button ([KeyboardButton]) and the program's
     *  setting for it (Edit program; null is automatic). */
    private lateinit var keyboardButton: KeyboardButton
    private var keyboardButtonMode: KeyboardButtonMode? = null

    private var compositorService: CompositorService? = null
    /** The surface was created while no compositor ran; [registerSurface] is owed. */
    private var surfaceAwaitsCompositor = false
    private var backCallback: Any? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            compositorService = (binder as CompositorService.LocalBinder).getService()
            compositorService?.registerActivity(activityId, this@CompositorActivity)
            // The service's onCreate has started the compositor by now.
            if (surfaceAwaitsCompositor && surfaceView.holder.surface.isValid) {
                registerSurface(surfaceView.holder)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            compositorService = null
        }
    }

    @Suppress("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Both legitimate launch paths (spawnActivity, a launcher tap) set a
        // `tawc://activity/<id>` data URI. Anything else (system relaunches an old Intent without data,
        // a stray `am start` from the user) is an orphaned task; finish
        // immediately so the recents card disappears.
        val id = intent?.data?.lastPathSegment
        if (id.isNullOrEmpty()) {
            Log.w(TAG, "CompositorActivity launched without tawc:// activityId — finishing")
            finishAndRemoveTask()
            return
        }
        activityId = id
        launchId = intent.getStringExtra(EXTRA_LAUNCH_ID)
        val launch = launchId?.let { LaunchRegistry.get(it) }
        if (launchId != null && launch == null) {
            // A launch splash restored after the process died, or already
            // closed: nothing will ever map into it.
            finishAndRemoveTask()
            return
        }
        if (NativeBridge.consumePendingFinishActivity(activityId)) {
            finishAndRemoveTask()
            return
        }
        NativeBridge.activityOpened(activityId)

        // Ensure and bind the CompositorService. The Service owns the
        // compositor thread (and runs xkb-data extraction) and survives
        // this Activity's lifetime.
        val serviceIntent = Intent(this, CompositorService::class.java)
        CompositorService.ensureRunning(this)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        screen = Screens.of(this)
        Screens.windowOn(activityId, this)
        // Android's display size may have changed, which recreates windows.
        NativeBridge.nativeSetOutputScale(Settings.outputScale)
        (scales[activityId] ?: launch?.scale ?: scaleOfApp())?.let {
            scale = it
            recentsBlur.enabled = it.blurRecents
        }
        shownScale = wantedScale()
        surfaceView = TawcSurfaceView(this)
        rootView = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val bars = surfaceInsets(insets)
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                keyboardHeight = bars.bottom - systemInsets(insets).bottom
                if (::keyboardButton.isInitialized) {
                    val ime = insets.isVisible(WindowInsetsCompat.Type.ime())
                    // The wish for a slow display depends on it.
                    if (ime != keyboardButton.imeVisible && (displayRateMhz != 0 || NativeBridge.isTerminal(activityId))) frameRateChanged()
                    keyboardButton.imeVisible = ime
                    // Key mode lasts while the keyboard it raised is up.
                    if (!ime) NativeBridge.setKeyMode(activityId, false)
                }
                insets
            }
        }
        // Under the launch splash, which is added later.
        keyboardButton = KeyboardButton(this, rootView) { onKeyboardButtonTap() }
        keyboardButton.physicalKeyboard = physicalKeyboardConnected()
        setContentView(rootView)
        lockCover = LockCover(this, activityId, databasesOf = { keePass.savedIn }, lifted = ::lockLifted)
        keePass = KeePassWindow(this, activityId) { lockCover.isUp }
        surfaceView.holder.addCallback(this)
        surfaceView.isFocusable = true
        surfaceView.isFocusableInTouchMode = true
        surfaceView.requestFocus()
        surfaceView.setOnTouchListener { _, event ->
            dispatchTouchToCompositor(event).also {
                // A movement may start: don't wait for the compositor to say so.
                setDisplayRate(0)
            }
        }
        applyPenHandwriting()
        surfaceView.setOnCapturedPointerListener { _, event -> dispatchCapturedPointer(event) }
        hideBars = launch?.fullscreen == StartFullscreen.BARS
        keyboardGate.showAtStart = launch?.keyboardAtStart == true || (launch == null && GlobalShortcuts.raisesKeyboard())
        desk = desks.getOrPut(activityId) { DeskFullscreen.Window() }
        compositorFullscreen = NativeBridge.fullscreenForActivity(activityId)
        followDesk()
        if (!NativeBridge.nativeIsCompositorRunning()) fullscreenOwed = compositorFullscreen
        applyCompositorFullscreen(compositorFullscreen)
        registerBackCallback()
        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))

        initialized = true
        if (launch != null) showLaunchSplash(launch)
        followKeepScreenOn()
        followKeyboardButton()
        followPointerEmulation()
        followScale()
        followRecentsBlur()
        followLock()
        followLook()
        followSite()
    }

    /** Name and icon in Android's recent apps follow edits of the entry, and
     *  a website's icon that arrives later. */
    private fun followLook() {
        val launch = launchId?.let { LaunchRegistry.get(it) }
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes) { app, writes -> app to writes }.collectLatest { (app, writes) ->
                if (app == null || writes == (launch?.storeWrites ?: 0)) return@collectLatest
                val entry = withContext(Dispatchers.IO) {
                    (EntryLauncher.find(applicationContext, app.first, app.second) as? EntryLauncher.Found.Entry)?.entry
                }
                if (entry == null) return@collectLatest
                val icon = withContext(Dispatchers.IO) { SyncthingPage.iconOf(applicationContext, entry) }
                editedLook = entry.name to icon
                applyTaskDescription(entry.name, icon)
            }
        }
    }

    /** A website goes to its other address when a VPN came or went, or its
     *  entry was edited: while its window is on screen, or as soon as it is
     *  again. */
    private fun followSite() {
        metadataScope.launch {
            combine(windowSite, onScreen) { site, shown -> site.takeIf { shown } }.collectLatest { site ->
                if (site == null) return@collectLatest
                WebApps.follow(applicationContext, site.first, site.second) {
                    EntryLauncher.moveSite(applicationContext, site.first, site.second)
                }
            }
        }
    }

    /** What touch does follows the window's program and edits made while it
     *  runs. Without a choice there the launch's holds (notes/input.md), but
     *  a website never takes over what its browser was started with. */
    private fun followPointerEmulation() {
        val launch = launchId?.let { LaunchRegistry.get(it) }
        var own = launch?.site == true || launch?.pointerEmulation != null
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes) { app, _ -> app }.collectLatest { app ->
                if (app == null) return@collectLatest
                val mode = withContext(Dispatchers.IO) { WebApps.pointerEmulation(applicationContext, app.first, app.second) }
                own = own || mode != null
                if (own) NativeBridge.nativeSetWindowPointerEmulation(activityId, mode?.ordinal ?: -1)
            }
        }
    }

    /** Of a further window of a program whose first one is known, or null. */
    private fun scaleOfApp(): WindowScale? =
        NativeBridge.openWindows().firstOrNull { it.activityId == activityId }?.let { appScales[it.installId to it.desktopId] }

    /** The resolution, GUI scale, slowest display rate and what a keyboard and mouse do follow the
     *  window's program and edits made while it runs. */
    private fun followScale() {
        metadataScope.launch { KeyboardAndMouse.connected.collect { checkScreen() } }
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes, WindowScale.changes) { app, _, _ -> app }.collectLatest { app ->
                if (app != null) {
                    val new = withContext(Dispatchers.IO) { WindowScale.load(applicationContext, app.first, app.second) }
                    val old = scale
                    scale = new
                    scales[activityId] = new
                    appScales[app] = new
                    if (new.minRate != old.minRate) frameRateChanged()
                }
                // Without a known app still the app-wide ones.
                followDesk()
                applyScale()
            }
        }
    }

    private fun wantedScale() = scale.ownGuiOn(screen) to scale.resolutionOn(screen)

    private fun applyScale() {
        val wanted = wantedScale()
        if (wanted == shownScale) return
        shownScale = wanted
        sizeSurface(surfaceView.width, surfaceView.height)
        // A new resolution ends up in surfaceChanged.
        if (!surfaceAwaitsCompositor && surfaceView.holder.surface.isValid) {
            val frame = surfaceView.holder.surfaceFrame
            surfaceChanged(frame.width(), frame.height())
        }
    }

    /** Another display, or this one at another density or with a keyboard and
     *  mouse now. Mostly Android recreates the Activity for the display, but
     *  not for one just like the last. */
    private fun checkScreen() {
        Screens.windowOn(activityId, this)
        val now = Screens.of(this)
        val changed = now != screen
        screen = now
        followDesk()
        if (!changed) return
        applyScale()
        frameRateChanged()
    }

    /** A keyboard and mouse came or went, the window got the screen to itself
     *  or shares it now, or there is another choice for this (notes/battery.md
     *  "Fullscreen with keyboard and mouse"). */
    private fun followDesk() {
        val before = desk.mode
        val fullscreen = desk.change(scale.deskFullscreenOn(screen, fills = !isInMultiWindowMode), compositorFullscreen)
        if (desk.mode == before) return
        fullscreen?.let(::setFullscreen)
        if (initialized) applyCompositorFullscreen(compositorFullscreen)
    }

    /** For the program too, as if it had asked. */
    private fun setFullscreen(fullscreen: Boolean) {
        compositorFullscreen = fullscreen
        NativeBridge.presetActivityFullscreen(activityId, fullscreen)
        fullscreenOwed = !NativeBridge.nativeSetFullscreen(activityId, fullscreen)
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (initialized) followDesk()
    }

    /** Unlike the rest of [scale], the distro's choice counts for a program
     *  TAWC has no entry for, too. */
    private fun followRecentsBlur() {
        metadataScope.launch {
            combine(windowApp, windowDistro, LauncherStore.writes, WindowScale.changes) { app, distro, _, _ ->
                app ?: (distro to "")
            }.collectLatest { (distro, entry) ->
                if (distro.isEmpty()) return@collectLatest
                recentsBlur.enabled = withContext(Dispatchers.IO) { WindowScale.load(applicationContext, distro, entry) }.blurRecents
            }
        }
    }

    /** The lock of the window's tile: no picture in the recent apps, and
     *  maybe a question each time it comes back. */
    private fun followLock() {
        val launch = launchId?.let { LaunchRegistry.get(it) }
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes) { app, _ -> app ?: openedFor ?: launch?.let { it.installId to it.desktopId } }.collectLatest { app ->
                if (app == null) return@collectLatest
                val lock = withContext(Dispatchers.IO) { DistroLock.tileLock(applicationContext, app.first, app.second) }
                recentsBlur.noPicture = lock != null
                val name = taskLook?.first ?: launch?.name ?: app.second
                lockCover.follow(LockCover.Guard(app.first, DistroLock.Tile(app.second, name)).takeIf { lock == DistroLock.TileLock.EACH_TIME })
            }
        }
    }

    /** The window has the keyboard and mouse again. */
    private fun lockLifted() {
        surfaceView.requestFocus()
        if (captureWanted && !captureReleasedByUser && hasWindowFocus()) surfaceView.requestPointerCapture()
        NativeBridge.replayPendingKeyboardForActivity(activityId, this)
        keePass.check()
    }

    /** Give the Surface [scale]'s share of the view's pixels. */
    private fun sizeSurface(width: Int, height: Int) {
        if (resolution >= 1f || width <= 0 || height <= 0) {
            surfaceView.holder.setSizeFromLayout()
        } else {
            surfaceView.holder.setFixedSize(surfacePixels(width), surfacePixels(height))
        }
    }

    private val resolution get() = scale.resolutionOn(screen)

    private fun surfacePixels(screen: Int): Int = (screen * resolution).roundToInt().coerceAtLeast(1)

    /** What the Surface really has per screen pixel: around a change it is
     *  still, or already, at another resolution. Without the rounding error,
     *  or resizing the window would change the scale all the time. */
    private fun surfaceResolution(width: Int): Float {
        val screen = surfaceView.width
        if (screen <= 0 || width == surfacePixels(screen)) return resolution
        return (width.toFloat() / screen).coerceAtMost(1f)
    }

    /** What the on-screen keyboard takes from the window's height, in screen
     *  pixels: programs keep their size, whatever is left. */
    private var keyboardHeight = 0

    private fun surfaceKeyboard(width: Int): Int = (keyboardHeight * surfaceResolution(width)).roundToInt()

    private fun surfaceChanged(width: Int, height: Int) =
        NativeBridge.nativeOnActivitySurfaceChanged(
            activityId, width, height, surfaceKeyboard(width), scale.ownGuiOn(screen), surfaceResolution(width),
        )

    /** The keyboard button's program, place and setting follow the window
     *  and edits made while it runs. */
    private fun followKeyboardButton() {
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes) { app, _ -> app }.collectLatest { app ->
                keyboardButton.setProgram(app?.let { "${it.first}/${it.second}" } ?: "")
                keyboardButtonMode = app?.let {
                    withContext(Dispatchers.IO) {
                        KeyboardButtonMode.fromKeyOrNull(LauncherStore(applicationContext).fields(it.first, it.second)?.keyboardButton)
                    }
                        ?: KeyboardButtonMode.defaultFor(it.second, launchedChromium(it.second))
                }
                keyboardButtonWantedChanged()
            }
        }
    }

    /** The launcher took this window's program for Chromium-family ([Launch.chromium]). */
    private fun launchedChromium(desktopId: String): Boolean =
        launchId?.let { LaunchRegistry.get(it) }?.takeIf { it.desktopId == desktopId }?.chromium == true

    /** The program's setting, else the compositor's view ([NativeBridge.onKeyboardButton]). */
    fun keyboardButtonWantedChanged() {
        if (!initialized) return
        keyboardButton.wanted = when (keyboardButtonMode) {
            KeyboardButtonMode.ALWAYS -> true
            KeyboardButtonMode.NEVER -> false
            null -> NativeBridge.keyboardButtonWanted(activityId)
        }
    }

    /**
     * Raise the keyboard by hand. With no text field to take it, typed
     * text goes to the window as key presses (key mode, [KeyPresses]): a
     * password field Qt keeps from IBus, or a program with no input method
     * TAWC can reach.
     */
    private fun onKeyboardButtonTap() {
        if (!NativeBridge.textFieldActive(activityId)) NativeBridge.setKeyMode(activityId, true)
        surfaceView.requestFocus()
        NativeBridge.imeOutput.restartInput(surfaceView)
        NativeBridge.imeOutput.showSoftInput(surfaceView)
    }

    /**
     * A physical keyboard types into every program, so the button hides
     * while one is connected: the test Android's keyboards use to stay
     * away (`InputMethodService.onEvaluateInputViewShown`), unless Android
     * is set to show the on-screen keyboard anyway.
     */
    private fun physicalKeyboardConnected(): Boolean {
        val c = resources.configuration
        if (c.keyboard == Configuration.KEYBOARD_NOKEYS || c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_YES) {
            return false
        }
        val showAnyway = runCatching {
            android.provider.Settings.Secure.getInt(contentResolver, "show_ime_with_hard_keyboard", 0) == 1
        }.getOrDefault(false)
        return !showAnyway
    }

    /** A keyboard cover folded or unfolded (`keyboardHidden`); plugging a
     *  keyboard in recreates the Activity instead. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::keyboardButton.isInitialized) keyboardButton.physicalKeyboard = physicalKeyboardConnected()
        if (initialized) checkScreen()
    }

    /** Keep the screen on while this window is visible, if the app's entry
     *  says so. Follows edits made while the app runs. */
    private fun followKeepScreenOn() {
        metadataScope.launch {
            combine(windowApp, LauncherStore.writes) { app, _ -> app }.collectLatest { app ->
                entryKeepsScreenOn = app != null && withContext(Dispatchers.IO) {
                    LauncherStore(applicationContext).fields(app.first, app.second)?.keepScreenOn == true
                }
                keepScreenOnChanged()
            }
        }
    }

    private var entryKeepsScreenOn = false

    /** The entry says so, or the program does while a video plays. */
    fun keepScreenOnChanged() {
        window.keepsScreenOn = entryKeepsScreenOn || NativeBridge.keepsScreenOn(activityId)
    }

    private fun showLaunchSplash(launch: Launch) {
        launch.attached = true
        openedFor = launch.installId to launch.desktopId
        launch.taskId = taskId
        if (launch.databases && launch.state.value == LaunchState.Waiting) keePass.starts(launch.installId)
        applyTaskDescription(launch.name, launch.iconPath)
        val splash = LaunchSplash(this, rootView, launch, close = ::close) { graphics ->
            EntryLauncher.relaunch(applicationContext, launch, graphics)
            close()
        }
        rootView.addView(splash.view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        splash.bind(metadataScope)
        launchSplash = splash
    }

    /** The compositor finished this host, or stopped. A launch splash
     *  may keep the task to show why the window went ([LaunchRegistry.windowClosed]);
     *  it needs no compositor for that. */
    fun finishFromCompositor() {
        // An error log must not hold the screen.
        windowApp.value = null
        windowSite.value = null
        NativeBridge.setKeepScreenOn(activityId, false)
        val id = launchId
        if (launchSplash != null && id != null) {
            if (LaunchRegistry.windowClosed(id)) return
            val state = LaunchRegistry.get(id)?.state?.value
            if (state == LaunchState.Closing || state is LaunchState.Exited) return
        }
        close()
    }

    /** Not the user, who swiped the task away, but TAWC finishes it. */
    private var closes = false

    private fun close() {
        closes = true
        finishAndRemoveTask()
    }

    /** Back isn't the program's while the lock's cover is up, or the splash
     *  or its log, where it closes the task. */
    private fun backIsOurs(): Boolean {
        if (lockCover.isUp) {
            moveTaskToBack(true)
            return true
        }
        if (launchSplash?.active != true) return false
        close()
        return true
    }

    override fun onDestroy() {
        if (initialized) {
            getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
            surfaceView.removeCallbacks(scrollStopRunnable)
            surfaceView.removeCallbacks(tapSettledRunnable)
            unregisterBackCallback()
            metadataScope.cancel()
            if (NativeBridge.activeInputConnection?.targetsView(surfaceView) == true) {
                NativeBridge.activeInputConnection = null
            }
            // A configuration change recreates this Activity at once under
            // the same activityId. Telling native it is gone would close
            // the window (xdg_toplevel.close) and drop its host, so keep
            // the host, the IME state and the task metadata for the new
            // instance; its surfaceCreated rebinds the host.
            if (!isChangingConfigurations) {
                scales.remove(activityId)
                desks.remove(activityId)
                Screens.windowGone(activityId)
                NativeBridge.setHalfFrameRate(activityId, false)
                NativeBridge.clearActivityImeState(activityId)
                val swiped = isFinishing && !closes
                // Back on the splash: the window still comes.
                val comes = !swiped && launchId?.let { LaunchRegistry.get(it) }?.windowComes == true
                launchId?.let { LaunchRegistry.release(it, swiped) }
                NativeBridge.nativeOnActivityDestroyed(activityId)
                if (swiped) SwipedWindows.closed(this, activityId, openedFor)
                if (!comes) openedFor?.let { SyncthingPage.windowClosed(it.first, it.second) }
            }
            compositorService?.unregisterActivity(activityId)
            if (!isChangingConfigurations) compositorService?.removeWindow(activityId)
            try {
                unbindService(serviceConnection)
            } catch (e: IllegalArgumentException) {
                // Service was never successfully bound — safe to ignore.
            }
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Android; kept for pre-OnBackInvoked dispatch.")
    override fun onBackPressed() {
        if (initialized) {
            if (backIsOurs()) return
            NativeBridge.nativeOnBackPressed(activityId)
        } else {
            super.onBackPressed()
        }
    }

    /** Between onStart and onStop: Android shows this window. */
    var started = false
        private set

    private var resumed = false

    override fun onStart() {
        super.onStart()
        started = true
        onScreen.value = true
        if (initialized) compositorService?.setWindowVisible(activityId, true)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (initialized) checkScreen()
        if (initialized && !surfaceAwaitsCompositor && surfaceView.holder.surface.isValid) {
            displaySpeedsUp()
            reportRefreshRate()
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) Screens.used(this)
        recentsBlur.topResumed(isTopResumedActivity)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        Screens.used(this)
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        started = false
        onScreen.value = false
        if (initialized) compositorService?.setWindowVisible(activityId, false)
        super.onStop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!initialized) return
        registerSurface(holder)
    }

    private fun registerSurface(holder: SurfaceHolder) {
        // On a cold start the surface can exist before the service (and
        // with it the compositor) does. A registration sent then is lost
        // and the window stays black, so it waits for the service.
        if (!NativeBridge.nativeIsCompositorRunning()) {
            surfaceAwaitsCompositor = true
            return
        }
        surfaceAwaitsCompositor = false
        // First, so that the program's window starts that way.
        if (fullscreenOwed) setFullscreen(compositorFullscreen)
        // Use the SurfaceFrame for the registration size — the holder
        // already knows the buffer geometry. The compositor falls back
        // to ANativeWindow_get{Width,Height} if these come in as 0.
        val frame = holder.surfaceFrame
        NativeBridge.nativeRegisterActivitySurface(
            activityId, holder.surface, frame.width(), frame.height(), surfaceKeyboard(frame.width()),
            scale.ownGuiOn(screen), surfaceResolution(frame.width()),
        )
        // A new surface starts at the full rate, in the compositor too.
        displayRateMhz = 0
        requestRefreshRate(holder)
    }

    /**
     * Ask for the display's fastest rate, or a slower one while the window
     * needs no more ([setDisplayRate]). Without a request Android keeps the app at 60 Hz
     * on a faster panel. The compositor renders on demand from vsync, so an
     * idle window still costs nothing per frame. An app throttled on screen
     * asks for half of the fastest, and draws no more than that even if
     * Android doesn't follow (notes/battery.md).
     */
    private fun requestRefreshRate(holder: SurfaceHolder) {
        val display = currentDisplay() ?: return
        val modes = display.supportedModes
        val maxMhz = RefreshRate.maxUsableMhz(modes.map { it.refreshRate }) ?: return
        val rates = RefreshRate.from(scale.minRate, display.ratesMhz())
        val half = NativeBridge.halfFrameRate(activityId)
        // A terminal needs no more than 60 Hz.
        val enough = rates.takeIf { NativeBridge.isTerminal(activityId) }?.firstOrNull { it in 59_000..61_000 } ?: maxMhz
        val fullMhz = if (half) maxMhz / 2 else enough
        NativeBridge.nativeSetMaxFrameRate(activityId, if (half) fullMhz else 0)
        NativeBridge.nativeSetDisplayRates(activityId, rates.toIntArray())
        val hz = minOf(displayRateMhz.takeIf { it > 0 } ?: fullMhz, fullMhz) / 1000f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Samsung only looks at the surface's, unless the window has one.
            // The window's changes with its next frame, too late to speed up.
            window.preferDisplayRate(if (displayRateMhz == 0) hz else 0f, hz)
            setSurfaceFrameRate(holder.surface, hz)
        } else {
            // API 29 has no per-window rate preference; name the mode.
            val current = display.mode
            val attributes = window.attributes
            modes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                .minByOrNull { kotlin.math.abs(it.refreshRate - hz) }
                ?.let { attributes.preferredDisplayModeId = it.modeId }
            window.attributes = attributes
        }
        reportRefreshRate()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun setSurfaceFrameRate(surface: Surface, hz: Float) {
        // The surface can be released under us; setFrameRate throws then.
        try {
            surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "setFrameRate($hz) on a released surface", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "setFrameRate($hz) rejected", e)
        }
    }

    /** A slower rate that shows the window as well, or 0
     *  (notes/rendering.md "Refresh rate"). */
    private var displayRateMhz = 0

    /** Until then the display is only on its way back to the full rate. */
    private var speedsUpUntilMs = 0L

    /** From the compositor, and from a touch that doesn't wait for it. */
    fun setDisplayRate(mhz: Int) {
        if (mhz == displayRateMhz || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        displayRateMhz = mhz
        if (mhz == 0) displaySpeedsUp()
        frameRateChanged()
    }

    private var gamepadUsedMs = 0L

    /** Its events go past the compositor, which has to know now and then. */
    private fun gamepadUsed() {
        val now = SystemClock.uptimeMillis()
        if (now - gamepadUsedMs < 1000) return
        gamepadUsedMs = now
        setDisplayRate(0)
        NativeBridge.nativeOtherInput()
    }

    private fun displaySpeedsUp() {
        speedsUpUntilMs = SystemClock.uptimeMillis() + SPEED_UP_MS
        surfaceView.postDelayed({ if (resumed) reportRefreshRate() }, SPEED_UP_MS)
    }

    fun frameRateChanged() {
        if (initialized && !surfaceAwaitsCompositor && surfaceView.holder.surface.isValid) requestRefreshRate(surfaceView.holder)
    }

    /**
     * Tell the compositor the rate the display actually runs at for us.
     * That can be below the request (user caps, per-app overrides), and it
     * changes later when the mode switch lands.
     */
    private fun reportRefreshRate() {
        val display = currentDisplay() ?: return
        val mhz = RefreshRate.usableMhz(display.refreshRate) ?: return
        // Slower for a moment, not a slower display.
        val forNow = displayRateMhz != 0 || SystemClock.uptimeMillis() < speedsUpUntilMs
        if (!forNow) Settings.outputRefreshMhz = mhz
        NativeBridge.nativeSetOutputRefreshRate(mhz, display.panelMhz(), forNow)
    }

    private fun currentDisplay(): Display? = shownOn

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            // Behind another window the rate is that window's, like 24 Hz on
            // a still home screen.
            if (resumed && displayId == currentDisplay()?.displayId) reportRefreshRate()
        }
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Not registered yet: the registration carries the size.
        if (!initialized || surfaceAwaitsCompositor) return
        surfaceChanged(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (!initialized) return
        surfaceAwaitsCompositor = false
        NativeBridge.nativeOnActivitySurfaceDestroyed(activityId)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!initialized) return
        if (hasFocus) {
            // Settings may have changed the opacity meanwhile.
            keyboardButton.opacity = Settings.keyboardButtonOpacity / 100f
            applyPenHandwriting()
            surfaceView.requestFocus()
            applyCompositorFullscreen(compositorFullscreen)
            if (captureWanted && !captureReleasedByUser && !lockCover.isUp) surfaceView.requestPointerCapture()
            // Copies made in other apps don't fire the clip-changed
            // listener while we're backgrounded (Android 10+); catch up.
            ClipboardBridge.syncOnWindowFocusGained()
        }
        compositorService?.setWindowFocused(activityId, hasFocus)
        NativeBridge.nativeOnActivityFocusChanged(activityId, hasFocus)
        if (hasFocus) {
            NativeBridge.replayPendingKeyboardForActivity(activityId, this)
        }
    }

    internal fun focusedInputConnectionForDev(): TawcInputConnection? {
        val ic = NativeBridge.activeInputConnection ?: return null
        return ic.takeIf { it.targetsView(surfaceView) }
    }

    /**
     * Dev-broker Back dispatch: same entry the system OnBackInvoked
     * callback (API 33+) and legacy [onBackPressed] route into.
     */
    internal fun dispatchBackForDev(): Boolean {
        if (!initialized) return false
        NativeBridge.nativeOnBackPressed(activityId)
        return true
    }

    internal fun activityIdForDev(): String = activityId

    /** Tap the keyboard button. False while it isn't shown. */
    internal fun tapKeyboardButtonForDev(): Boolean {
        if (!initialized || !keyboardButton.view.isShown) return false
        val v = keyboardButton.view
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(now, now, action, v.width / 2f, v.height / 2f, 0)
            v.dispatchTouchEvent(e)
            e.recycle()
        }
        return true
    }

    internal fun updateEditableTextFromCompositor(
        text: String,
        selStart: Int,
        selEnd: Int,
        authoritative: Boolean,
    ) {
        val ic = NativeBridge.activeInputConnection ?: return
        if (ic.targetsView(surfaceView)) {
            ic.updateFromCompositor(text, selStart, selEnd, authoritative)
        }
    }

    internal fun showKeyboardFromCompositor(raise: Int) {
        // Asked for again once the cover is gone.
        if (!initialized || lockCover.isUp) return
        surfaceView.requestFocus()
        // A program focusing a text field by itself does not raise the
        // keyboard; a tap does (KeyboardGate).
        val show = keyboardGate.requested(SystemClock.uptimeMillis(), raise) || !NativeBridge.imeOutput.waitsForTap
        if (!show || !hasWindowFocus()) return
        NativeBridge.imeOutput.showSoftInput(surfaceView)
    }

    internal fun hideKeyboardFromCompositor() {
        if (!initialized) return
        keyboardGate.withdrawn(SystemClock.uptimeMillis())
        NativeBridge.imeOutput.hideSoftInput(surfaceView)
    }

    /** A finger or the primary mouse button went down at ([x], [y]). */
    private fun keyboardTapDown(x: Float, y: Float, mouse: Boolean = false) {
        keyboardGate.touched(SystemClock.uptimeMillis(), mouse)
        tapDownX = x
        tapDownY = y
        tapCandidate = true
    }

    /** It moved: past the touch slop this is a drag, not a tap. */
    private fun keyboardTapMoved(x: Float, y: Float) {
        if (!tapCandidate) return
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        if (abs(x - tapDownX) > slop || abs(y - tapDownY) > slop) tapCandidate = false
    }

    /** It went up. After a tap, raise the keyboard if a text field still
     *  wants it once the program had time to move focus elsewhere. */
    private fun keyboardTapUp(mouse: Boolean = false) {
        keyboardGate.touched(SystemClock.uptimeMillis(), mouse)
        if (!tapCandidate) return
        tapCandidate = false
        surfaceView.removeCallbacks(tapSettledRunnable)
        surfaceView.postDelayed(tapSettledRunnable, KeyboardGate.SETTLE_MS)
    }

    internal fun restartInputFromCompositor() {
        if (!initialized) return
        NativeBridge.imeOutput.restartInput(surfaceView)
    }

    internal fun dispatchHardwareKeyForDev(
        keycode: Int,
        pressed: Boolean,
        repeatCount: Int = 0,
    ): Boolean {
        val action = if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(now, now, action, keycode, repeatCount.coerceAtLeast(0), 0)
        // Mirror ViewRootImpl: pre-IME stage first, then normal dispatch.
        return window.decorView.dispatchKeyEventPreIme(event) || dispatchKeyEvent(event)
    }

    /** A debug-hook controller event, down the path real ones take. */
    internal fun dispatchGamepadEventForDev(event: InputEvent): Boolean = when (event) {
        is KeyEvent -> window.decorView.dispatchKeyEventPreIme(event) || dispatchKeyEvent(event)
        is MotionEvent -> dispatchGenericMotionEvent(event)
        else -> false
    }

    fun setFullscreenFromCompositor(fullscreen: Boolean) {
        if (!initialized) {
            compositorFullscreen = fullscreen
            return
        }
        applyCompositorFullscreen(fullscreen)
    }

    fun setTaskMetadata(window: OpenWindow) {
        if (!initialized || window.activityId != activityId) return
        // Its program may have asked before the window knew its pid.
        keepScreenOnChanged()
        // The launched entry, which a shortcut's window can't be traced back
        // to; else what the window itself says.
        val launched = launchId?.let { LaunchRegistry.get(it) }
        windowDistro.value = launched?.installId ?: window.installId
        keePass.follow(windowDistro.value, window)
        val app = launched?.let { it.installId to it.desktopId }
            ?: (window.installId to window.desktopId).takeIf { it.first.isNotEmpty() && it.second.isNotEmpty() }
        if (app != windowApp.value) editedLook = null
        windowApp.value = app
        if (app != null) openedFor = app
        windowSite.value = app?.takeIf { window.appId.equals(it.second, ignoreCase = true) }
        // The program's name, as on its tile, not the title: that is what
        // Android shows for other apps, and it gives nothing away.
        val (label, icon) = editedLook ?: Pair(
            launched?.name ?: window.desktopName.ifBlank {
                window.title.ifBlank { window.appId.ifBlank { getString(me.phie.tawc.R.string.app_name) } }
            },
            launched?.iconPath?.ifEmpty { null } ?: window.iconPath,
        )
        applyTaskDescription(label, icon)
    }

    /** Recents label and icon; the latest call wins over slower decodes. */
    private fun applyTaskDescription(label: String, iconPath: String) {
        if (taskLook == label to iconPath) return
        taskLook = label to iconPath
        val version = ++taskMetadataVersion
        metadataScope.launch {
            // Without an icon the same mark as on the tile: Android would show
            // TAWC's own.
            val icon = withContext(Dispatchers.IO) {
                val size = taskIconSizePx()
                IconLoader.appIcon(iconPath, size)
                    ?: getDrawable(me.phie.tawc.R.drawable.ic_app_fallback)?.toBitmap(size, size)
            }
            if (!initialized || version != taskMetadataVersion || isFinishing || isDestroyed) {
                return@launch
            }
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(label, icon))
        }
    }

    /** With a keyboard and mouse also while the program isn't in its own
     *  fullscreen mode, or has left it. */
    private val barsHidden get() = compositorFullscreen || hideBars || desk.mode != DeskFullscreen.OFF

    private fun applyCompositorFullscreen(fullscreen: Boolean) {
        compositorFullscreen = fullscreen
        desk.isNow(fullscreen)
        val immersive = barsHidden
        if (immersive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        if (::rootView.isInitialized) ViewCompat.requestApplyInsets(rootView)
    }

    private fun systemInsets(insets: WindowInsetsCompat): Insets =
        if (barsHidden) {
            Insets.NONE
        } else {
            insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        }

    private fun surfaceInsets(insets: WindowInsetsCompat): Insets {
        val system = systemInsets(insets)
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        return Insets.of(
            maxOf(system.left, ime.left),
            maxOf(system.top, ime.top),
            maxOf(system.right, ime.right),
            maxOf(system.bottom, ime.bottom),
        )
    }

    private fun taskIconSizePx(): Int = (TASK_ICON_SIZE_DP * resources.displayMetrics.density).toInt()

    private fun registerBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        registerBackCallbackApi33()
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        unregisterBackCallbackApi33()
    }

    private fun registerBackCallbackApi33() {
        val callback = OnBackInvokedCallback {
            if (initialized && !backIsOurs()) NativeBridge.nativeOnBackPressed(activityId)
        }
        backCallback = callback
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            callback,
        )
    }

    private fun unregisterBackCallbackApi33() {
        val callback = backCallback as? OnBackInvokedCallback ?: return
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        backCallback = null
    }

    /**
     * Custom SurfaceView that provides our InputConnection to the IME.
     * This makes the view act as a text input target for Gboard.
     */
    private inner class TawcSurfaceView(context: Context) : SurfaceView(context) {
        /** Runs before SurfaceView resizes its Surface. */
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            sizeSurface(w, h)
        }

        /** Hardware keys are taken here, before the IME stage: Gboard
         *  otherwise eats some of them (Backspace's ACTION_UP, letters it
         *  commits as text), leaving keys stuck down in the client. Keys
         *  the IME itself sends skip this stage and land in [onKeyDown]. */
        override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
            // Controller buttons and D-pad go to /dev/input, not the keyboard.
            if (Gamepads.onKeyEvent(event)) {
                gamepadUsed()
                return true
            }
            releaseCaptureOnCtrlAlt(event)
            if (dispatchHardwareKeyToCompositor(event)) {
                return true
            }
            return super.dispatchKeyEventPreIme(event)
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            if (swallowMouseButtonKey(event)) {
                return true
            }
            if (dispatchHardwareKeyToCompositor(event)) {
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
            if (swallowMouseButtonKey(event)) {
                return true
            }
            if (dispatchHardwareKeyToCompositor(event)) {
                return true
            }
            return super.onKeyUp(keyCode, event)
        }

        /** Android raises `KEYCODE_BACK`/`KEYCODE_FORWARD` alongside the
         *  mouse side buttons. Those already went out as `BTN_SIDE`/
         *  `BTN_EXTRA`, so consume the key here — otherwise a mouse Back
         *  click would also run the Android Back policy (dismiss popup /
         *  leave fullscreen / send Escape). */
        private fun swallowMouseButtonKey(event: KeyEvent): Boolean =
            event.isFromSource(InputDevice.SOURCE_MOUSE) &&
                (event.keyCode == KeyEvent.KEYCODE_BACK ||
                    event.keyCode == KeyEvent.KEYCODE_FORWARD)

        /** Wheel (`ACTION_SCROLL`) and mouse button press/release actions
         *  arrive here rather than through the touch listener. */
        override fun onGenericMotionEvent(event: MotionEvent): Boolean {
            // Taken here, Android doesn't turn sticks and hats into D-pad keys.
            if (Gamepads.onMotionEvent(event)) {
                gamepadUsed()
                return true
            }
            if (isPenAsMouse(event)) {
                return dispatchPenAsMouse(event)
            }
            if (event.isFromSource(InputDevice.SOURCE_MOUSE) &&
                dispatchPointerToCompositor(event)
            ) {
                return true
            }
            return super.onGenericMotionEvent(event)
        }

        /** Android routes hover actions here first and only falls through to
         *  [onGenericMotionEvent] if this returns false, so hook it
         *  explicitly rather than relying on the fall-through. */
        override fun onHoverEvent(event: MotionEvent): Boolean {
            if (isPenAsMouse(event)) {
                return dispatchPenAsMouse(event)
            }
            if (event.isFromSource(InputDevice.SOURCE_MOUSE) &&
                dispatchPointerToCompositor(event)
            ) {
                return true
            }
            return super.onHoverEvent(event)
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            val (inputType, extraFlags) = NativeBridge.imeEditorInfoForActivity(activityId)
            outAttrs.inputType = inputType
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_ACTION_NONE or extraFlags
            return TawcInputConnection(this, { NativeBridge.inKeyMode(activityId) }) { shortcutKeys.press(KeyCombo.of(it), soft = true) }
        }

        private fun dispatchHardwareKeyToCompositor(event: KeyEvent): Boolean {
            val pressed = when (event.action) {
                KeyEvent.ACTION_DOWN -> true
                KeyEvent.ACTION_UP -> false
                else -> return false
            }
            if (shortcutKeys.onKey(event)) {
                // Alt alone, pressed and released, opens the menu of many programs.
                if (pressed && event.repeatCount == 0 && !event.isCtrlPressed && (event.isAltPressed || event.isMetaPressed)) {
                    for (down in listOf(true, false)) NativeBridge.nativeOnHardwareKeyEvent(activityId, KeyEvent.KEYCODE_CTRL_LEFT, down, 0)
                }
                return true
            }
            return NativeBridge.nativeOnHardwareKeyEvent(
                activityId,
                event.keyCode,
                pressed,
                event.repeatCount,
            )
        }
    }

    private fun dispatchTouchToCompositor(event: MotionEvent): Boolean {
        // Source split. A mouse click reaches the touch listener as
        // ACTION_DOWN/MOVE/UP, so without this a single click would deliver
        // both a wl_touch.down and a wl_pointer.button and clients would
        // double-handle it. A pen is a mouse while Settings.penAsMouse is
        // on, else a finger; a real zwp_tablet_v2 path is out of scope.
        // Anything else (rotary encoders, gamepads) is not ours.
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return dispatchPointerToCompositor(event)
        }
        if (isPenAsMouse(event)) {
            return dispatchPenAsMouse(event)
        }
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
            !event.isFromSource(InputDevice.SOURCE_STYLUS)
        ) {
            return false
        }
        val actionMasked = event.actionMasked
        when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                // Only one finger taps.
                if (actionMasked == MotionEvent.ACTION_DOWN) keyboardTapDown(event.x, event.y) else tapCandidate = false
                touchSlop.down(event.getPointerId(idx), event.getX(idx), event.getY(idx))
                NativeBridge.nativeOnTouchEvent(
                    activityId, actionMasked, event.getPointerId(idx),
                    event.getX(idx), event.getY(idx), event.eventTime, false
                )
            }
            MotionEvent.ACTION_MOVE -> {
                keyboardTapMoved(event.x, event.y)
                // Each finger goes out once it is known whether another
                // follows: the program gets them as one frame.
                var next = -1
                for (i in 0 until event.pointerCount) {
                    if (!touchSlop.moved(event.getPointerId(i), event.getX(i), event.getY(i))) continue
                    if (next >= 0) forwardTouchMove(event, next, more = true)
                    next = i
                }
                if (next >= 0) forwardTouchMove(event, next, more = false)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (actionMasked == MotionEvent.ACTION_UP) keyboardTapUp()
                touchSlop.up(event.getPointerId(idx))
                NativeBridge.nativeOnTouchEvent(
                    activityId, actionMasked, event.getPointerId(idx),
                    event.getX(idx), event.getY(idx), event.eventTime, false
                )
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCandidate = false
                touchSlop.clear()
                for (i in 0 until event.pointerCount) {
                    NativeBridge.nativeOnTouchEvent(
                        activityId, actionMasked, event.getPointerId(i),
                        event.getX(i), event.getY(i), event.eventTime, false
                    )
                }
            }
        }
        return true
    }

    private fun forwardTouchMove(event: MotionEvent, i: Int, more: Boolean) {
        NativeBridge.nativeOnTouchEvent(
            activityId, MotionEvent.ACTION_MOVE, event.getPointerId(i),
            event.getX(i), event.getY(i), event.eventTime, more
        )
    }

    /** A client locked the pointer (or let it go): capture the mouse.
     *  Android then draws no cursor and sends raw relative motion. */
    fun setPointerCaptureFromCompositor(capture: Boolean) {
        if (!initialized) return
        captureWanted = capture
        captureReleasedByUser = false
        if (capture) {
            if (hasWindowFocus() && !lockCover.isUp) surfaceView.requestPointerCapture()
        } else if (surfaceView.hasPointerCapture()) {
            surfaceView.releasePointerCapture()
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        if (!initialized) return
        NativeBridge.nativeOnPointerCaptureChanged(activityId, hasCapture, SystemClock.uptimeMillis())
    }

    /** Ctrl+Alt gives a captured mouse back, as in VM viewers. */
    private fun releaseCaptureOnCtrlAlt(event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN || !surfaceView.hasPointerCapture()) return
        val ctrlAlt = when (event.keyCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> event.isAltPressed
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> event.isCtrlPressed
            else -> false
        }
        if (ctrlAlt) {
            captureReleasedByUser = true
            surfaceView.releasePointerCapture()
        }
    }

    /**
     * Mouse events while captured: raw relative motion (summed over the
     * batch) goes out as relative motion only, buttons and wheel as usual.
     * Touchpads report absolute fingers when captured; they are dropped.
     */
    private fun dispatchCapturedPointer(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return false
        var dx = event.x
        var dy = event.y
        for (i in 0 until event.historySize) {
            dx += event.getHistoricalX(i)
            dy += event.getHistoricalY(i)
        }
        if (dx != 0f || dy != 0f) {
            NativeBridge.nativeOnPointerEvent(
                activityId, POINTER_KIND_RELATIVE, dx, dy,
                0, false, 0f, 0f, false, false, event.eventTime,
            )
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> sendPointerScroll(event)
            MotionEvent.ACTION_CANCEL -> syncMouseButtons(event, 0)
            else -> syncMouseButtons(event, event.buttonState)
        }
        return true
    }

    /** Apply a cursor the compositor derived from the client's cursor
     *  request. Android draws the sprite; TAWC never renders one itself. */
    fun setPointerIconFromCompositor(icon: PointerIcon) {
        if (!initialized) return
        surfaceView.pointerIcon = icon
    }

    /**
     * Translate one mouse-source [MotionEvent] into `wl_pointer` events.
     *
     * Motion and button state both arrive on the same events: moves with a
     * button held come through the touch listener as ACTION_MOVE, moves
     * without one come through [TawcSurfaceView.onHoverEvent]. Android
     * reports buttons as a bitmask rather than per-button actions, so
     * presses and releases come from diffing that mask —
     * ACTION_BUTTON_PRESS/RELEASE are ignored because the diff already
     * covers them.
     *
     * ACTION_HOVER_EXIT is deliberately dropped, not mapped to
     * `wl_pointer.leave`: Android synthesizes one before every mouse
     * ACTION_DOWN (and a HOVER_ENTER after the matching UP), and wrapping
     * every click in leave/enter closes GTK menus and breaks drags. Real
     * leaves come from the compositor on focus loss / surface destroy.
     */
    private fun dispatchPointerToCompositor(event: MotionEvent): Boolean {
        KeyboardAndMouse.moved(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A click takes back a mouse given up with Ctrl+Alt.
                if (captureWanted && !surfaceView.hasPointerCapture()) {
                    captureReleasedByUser = false
                    surfaceView.requestPointerCapture()
                    return true
                }
                // A primary click is a tap (0: producers that leave the mask empty).
                if (event.buttonState == 0 || event.buttonState and MotionEvent.BUTTON_PRIMARY != 0) {
                    keyboardTapDown(event.x, event.y, mouse = true)
                }
                sendPointerMotion(event)
                // A mouse ACTION_DOWN unambiguously means a button went
                // down, but not every producer fills in the mask: Android's
                // own `input mouse motionevent DOWN` injector leaves
                // buttonState at 0. Real hardware always sets it; assume the
                // primary button when it doesn't, so a click is never
                // silently dropped.
                syncMouseButtons(
                    event,
                    event.buttonState.takeIf { it != 0 } ?: MotionEvent.BUTTON_PRIMARY,
                )
            }
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> keyboardTapMoved(event.x, event.y)
                    MotionEvent.ACTION_UP -> keyboardTapUp(mouse = true)
                }
                sendPointerMotion(event)
                // ACTION_MOVE only comes with a button held; the same
                // injector leaves the mask at 0 here too.
                if (event.actionMasked != MotionEvent.ACTION_MOVE || event.buttonState != 0) {
                    syncMouseButtons(event, event.buttonState)
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> Unit
            MotionEvent.ACTION_CANCEL -> {
                tapCandidate = false
                if (mouseButtonState != 0) {
                    NativeBridge.nativeOnPointerEvent(
                        activityId, POINTER_KIND_CANCEL, event.x, event.y,
                        0, false, 0f, 0f, false, false, event.eventTime,
                    )
                }
                syncMouseButtons(event, 0)
            }
            MotionEvent.ACTION_SCROLL -> {
                sendPointerMotion(event)
                sendPointerScroll(event)
            }
            else -> return false
        }
        return true
    }

    /** Android starts handwriting from a pen stroke over a text editor
     *  view; while the pen is a mouse that stroke is a drag. */
    private fun applyPenHandwriting() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            surfaceView.isAutoHandwritingEnabled = !Settings.penAsMouse
        }
    }

    private fun isPenAsMouse(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_STYLUS) &&
            PenMouse.isPenTool(event.getToolType(event.actionIndex)) &&
            Settings.penAsMouse

    /**
     * The pen as a mouse (notes/input.md "Pen"): hovering moves the
     * pointer, the tip holds the button [PenMouse.tipButton] picks as it
     * touches, until it lifts. HOVER_EXIT is dropped as for a mouse, so
     * the pointer rests where the pen left. Everything else from the pen
     * (button press actions, extra pointers) is swallowed, so Android
     * runs no long-press or context-click of its own.
     */
    private fun dispatchPenAsMouse(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> sendPointerMotion(event)
            MotionEvent.ACTION_DOWN -> {
                val button = PenMouse.tipButton(event.buttonState)
                if (button == MotionEvent.BUTTON_PRIMARY) keyboardTapDown(event.x, event.y, mouse = true)
                sendPointerMotion(event)
                syncMouseButtons(event, button)
            }
            MotionEvent.ACTION_MOVE -> {
                keyboardTapMoved(event.x, event.y)
                sendPointerMotion(event)
            }
            MotionEvent.ACTION_UP -> {
                keyboardTapUp(mouse = true)
                sendPointerMotion(event)
                syncMouseButtons(event, 0)
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCandidate = false
                if (mouseButtonState != 0) {
                    NativeBridge.nativeOnPointerEvent(
                        activityId, POINTER_KIND_CANCEL, event.x, event.y,
                        0, false, 0f, 0f, false, false, event.eventTime,
                    )
                }
                syncMouseButtons(event, 0)
            }
        }
        return true
    }

    private fun sendPointerMotion(event: MotionEvent) {
        NativeBridge.nativeOnPointerEvent(
            activityId, POINTER_KIND_MOTION, event.x, event.y,
            0, false, 0f, 0f, false, false, event.eventTime,
        )
    }

    /** Emit one button event per bit that changed since the last event. */
    private fun syncMouseButtons(event: MotionEvent, rawMask: Int) {
        val mask = rawMask and MOUSE_BUTTON_MASK
        var changed = mask xor mouseButtonState
        if (changed == 0) return
        mouseButtonState = mask
        while (changed != 0) {
            val bit = changed and -changed
            changed = changed and bit.inv()
            NativeBridge.nativeOnPointerEvent(
                activityId, POINTER_KIND_BUTTON, event.x, event.y,
                bit, (mask and bit) != 0, 0f, 0f, false, false, event.eventTime,
            )
        }
    }

    private fun sendPointerScroll(event: MotionEvent) {
        val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hscroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (vscroll == 0f && hscroll == 0f) return
        // A touchpad scroll is a finger gesture, not wheel detents. GTK only
        // settles its kinetic scrolling on the axis_stop that ends one, and
        // Android has no gesture-end event, so time it out.
        val fromTouchpad = event.device?.supportsSource(InputDevice.SOURCE_TOUCHPAD) == true
        NativeBridge.nativeOnPointerEvent(
            activityId, POINTER_KIND_AXIS, event.x, event.y,
            0, false, vscroll, hscroll, fromTouchpad, false, event.eventTime,
        )
        surfaceView.removeCallbacks(scrollStopRunnable)
        if (fromTouchpad) {
            surfaceView.postDelayed(scrollStopRunnable, SCROLL_STOP_DELAY_MS)
        }
    }

    /**
     * Debug-broker hook used by integration tests that need deterministic
     * multi-touch. Events are dispatched through the SurfaceView, so this
     * still exercises the Activity's MotionEvent decoding before JNI.
     */
    fun injectTouchSequenceForDev(
        kind: String,
        logicalX: Float? = null,
        logicalY: Float? = null,
        logicalX2: Float? = null,
        logicalY2: Float? = null,
    ): String? {
        val width = surfaceView.width.toFloat()
        val height = surfaceView.height.toFloat()
        if (width <= 0f || height <= 0f) {
            return "surfaceView has no size yet (${surfaceView.width}x${surfaceView.height})"
        }

        val downTime = SystemClock.uptimeMillis()
        var eventTime = downTime

        fun point(xFrac: Float, yFrac: Float): Pair<Float, Float> =
            (xFrac * width) to (yFrac * height)

        fun logicalPoint(): Pair<Float, Float> {
            val x = logicalX ?: return point(0.30f, 0.35f)
            val y = logicalY ?: return point(0.30f, 0.35f)
            return (x * scale.guiOn(screen)) to (y * scale.guiOn(screen))
        }

        fun send(
            actionMasked: Int,
            actionIndex: Int,
            ids: IntArray,
            points: Array<Pair<Float, Float>>,
        ) {
            eventTime += 16
            val props = Array(ids.size) { i ->
                MotionEvent.PointerProperties().apply {
                    id = ids[i]
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(ids.size) { i ->
                MotionEvent.PointerCoords().apply {
                    x = points[i].first
                    y = points[i].second
                    pressure = 1f
                    size = 0.08f
                }
            }
            val action = if (
                actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
                actionMasked == MotionEvent.ACTION_POINTER_UP
            ) {
                actionMasked or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            } else {
                actionMasked
            }
            val event = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                ids.size,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            try {
                surfaceView.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }

        fun lerp(a: Float, b: Float, i: Int, steps: Int): Float =
            a + (b - a) * (i.toFloat() / steps.toFloat())

        when (kind) {
            "tap" -> {
                val p = point(0.30f, 0.35f)
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(p))
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(p))
            }
            // A tap split in two, so a test can hold in between (long press).
            "press" -> send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(point(0.30f, 0.35f)))
            "release" -> send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(point(0.30f, 0.35f)))
            "tap-logical" -> {
                if (logicalX == null || logicalY == null) {
                    return "tap-logical requires x and y"
                }
                val p = logicalPoint()
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(p))
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(p))
            }
            "tap-outside-popup" -> {
                val p = point(0.80f, 0.80f)
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(p))
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(p))
            }
            "tap-menu-a" -> {
                val p = point(0.30f, 0.10f)
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(p))
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(p))
            }
            "tap-menu-b" -> {
                val p = point(0.65f, 0.10f)
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(p))
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(p))
            }
            "drag" -> {
                val ids = intArrayOf(0)
                send(MotionEvent.ACTION_DOWN, 0, ids, arrayOf(point(0.25f, 0.35f)))
                for (i in 1..6) {
                    send(
                        MotionEvent.ACTION_MOVE,
                        0,
                        ids,
                        arrayOf(point(lerp(0.25f, 0.70f, i, 6), lerp(0.35f, 0.60f, i, 6))),
                    )
                }
                send(MotionEvent.ACTION_UP, 0, ids, arrayOf(point(0.70f, 0.60f)))
            }
            "drag-logical" -> {
                if (logicalX == null || logicalY == null || logicalX2 == null || logicalY2 == null) {
                    return "drag-logical requires x, y, x2 and y2"
                }
                val scale = this@CompositorActivity.run { scale.guiOn(screen) }
                val ids = intArrayOf(0)
                fun at(i: Int) = (lerp(logicalX, logicalX2, i, 6) * scale) to (lerp(logicalY, logicalY2, i, 6) * scale)
                send(MotionEvent.ACTION_DOWN, 0, ids, arrayOf(at(0)))
                for (i in 1..6) {
                    send(MotionEvent.ACTION_MOVE, 0, ids, arrayOf(at(i)))
                }
                send(MotionEvent.ACTION_UP, 0, ids, arrayOf(at(6)))
            }
            "multitouch" -> {
                send(MotionEvent.ACTION_DOWN, 0, intArrayOf(0), arrayOf(point(0.25f, 0.35f)))
                send(
                    MotionEvent.ACTION_POINTER_DOWN,
                    1,
                    intArrayOf(0, 1),
                    arrayOf(point(0.25f, 0.35f), point(0.75f, 0.35f)),
                )
                for (i in 1..6) {
                    send(
                        MotionEvent.ACTION_MOVE,
                        0,
                        intArrayOf(0, 1),
                        arrayOf(
                            point(lerp(0.25f, 0.35f, i, 6), lerp(0.35f, 0.55f, i, 6)),
                            point(lerp(0.75f, 0.65f, i, 6), lerp(0.35f, 0.55f, i, 6)),
                        ),
                    )
                }
                send(
                    MotionEvent.ACTION_POINTER_UP,
                    1,
                    intArrayOf(0, 1),
                    arrayOf(point(0.35f, 0.55f), point(0.65f, 0.55f)),
                )
                send(MotionEvent.ACTION_UP, 0, intArrayOf(0), arrayOf(point(0.35f, 0.55f)))
            }
            else -> return "unknown touch sequence '$kind'"
        }

        return null
    }

    /**
     * Debug-broker mouse injection (`inject-pointer`). Builds real
     * `SOURCE_MOUSE` MotionEvents and dispatches them through the
     * SurfaceView, so the Activity's own decoding — the source split, the
     * button-mask diff, the hover rules — is what the test exercises.
     *
     * `kind`:
     *  - `move` — one hover move
     *  - `button` — Android's full click sequence for `button` (default
     *    `primary`): HOVER_EXIT, DOWN, BUTTON_PRESS, BUTTON_RELEASE, UP,
     *    HOVER_ENTER. The hover events are part of the shape on purpose:
     *    they are what a click must *not* turn into a leave/enter pair.
     *  - `scroll` / `hscroll` — one ACTION_SCROLL of `amount` detents
     *  - `hover-exit` — a bare HOVER_EXIT
     *
     * Coordinates are Wayland logical, like `inject-touch`'s `tap-logical`.
     */
    fun injectPointerSequenceForDev(
        kind: String,
        logicalX: Float? = null,
        logicalY: Float? = null,
        button: String? = null,
        amount: Float = 1f,
    ): String? {
        val width = surfaceView.width.toFloat()
        val height = surfaceView.height.toFloat()
        if (width <= 0f || height <= 0f) {
            return "surfaceView has no size yet (${surfaceView.width}x${surfaceView.height})"
        }

        val x = logicalX?.let { it * scale.guiOn(screen) } ?: (0.30f * width)
        val y = logicalY?.let { it * scale.guiOn(screen) } ?: (0.35f * height)

        val buttonBit = when (button ?: "primary") {
            "primary" -> MotionEvent.BUTTON_PRIMARY
            "secondary" -> MotionEvent.BUTTON_SECONDARY
            "tertiary" -> MotionEvent.BUTTON_TERTIARY
            "back" -> MotionEvent.BUTTON_BACK
            "forward" -> MotionEvent.BUTTON_FORWARD
            else -> return "unknown button '$button'"
        }

        val downTime = SystemClock.uptimeMillis()
        var eventTime = downTime

        fun send(action: Int, buttonState: Int, vscroll: Float, hscroll: Float) {
            eventTime += 16
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    if (vscroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll)
                    if (hscroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll)
                },
            )
            val event = MotionEvent.obtain(
                downTime, eventTime, action, 1, props, coords,
                0, buttonState, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0,
            )
            try {
                // Android splits pointer dispatch the same way: DOWN/MOVE/UP
                // go to the touch path, everything else (hover, scroll,
                // button press/release) to generic motion.
                when (action) {
                    MotionEvent.ACTION_DOWN,
                    MotionEvent.ACTION_MOVE,
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> surfaceView.dispatchTouchEvent(event)
                    else -> surfaceView.dispatchGenericMotionEvent(event)
                }
            } finally {
                event.recycle()
            }
        }

        when (kind) {
            "move" -> send(MotionEvent.ACTION_HOVER_MOVE, 0, 0f, 0f)
            "hover-exit" -> send(MotionEvent.ACTION_HOVER_EXIT, 0, 0f, 0f)
            "button" -> {
                send(MotionEvent.ACTION_HOVER_EXIT, 0, 0f, 0f)
                send(MotionEvent.ACTION_DOWN, buttonBit, 0f, 0f)
                send(MotionEvent.ACTION_BUTTON_PRESS, buttonBit, 0f, 0f)
                send(MotionEvent.ACTION_BUTTON_RELEASE, 0, 0f, 0f)
                send(MotionEvent.ACTION_UP, 0, 0f, 0f)
                send(MotionEvent.ACTION_HOVER_ENTER, 0, 0f, 0f)
            }
            "scroll" -> send(MotionEvent.ACTION_SCROLL, 0, amount, 0f)
            "hscroll" -> send(MotionEvent.ACTION_SCROLL, 0, 0f, amount)
            else -> return "unknown pointer sequence '$kind'"
        }

        return null
    }

    companion object {
        /** How long the display may take to reach a new rate. */
        private const val SPEED_UP_MS = 1000L

        private const val TAG = "tawc"
        private const val TASK_ICON_SIZE_DP = 96
        private const val EXTRA_LAUNCH_ID = "launchId"

        /** [scale] by activityId, for the next instance of a recreated one.
         *  Main thread only. */
        private val scales = HashMap<String, WindowScale>()

        /** The same for [desk]. */
        private val desks = HashMap<String, DeskFullscreen.Window>()

        /** The last [scale] of each program (install id, entry id). Main thread only. */
        private val appScales = HashMap<Pair<String, String>, WindowScale>()

        /** A new task for the window [activityId]. For a launcher tap that is
         *  the launch's id: first the splash, then the program's first window
         *  in the same task ([LaunchRegistry]). */
        fun windowIntent(context: Context, activityId: String): Intent =
            Intent(context, CompositorActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse("tawc://activity/$activityId")
                if (LaunchRegistry.get(activityId) != null) putExtra(EXTRA_LAUNCH_ID, activityId)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            }

        // NativeBridge.nativeOnPointerEvent `kind` values.
        private const val POINTER_KIND_MOTION = 0
        private const val POINTER_KIND_BUTTON = 1
        private const val POINTER_KIND_AXIS = 2
        private const val POINTER_KIND_CANCEL = 3
        private const val POINTER_KIND_RELATIVE = 4

        /** The five mouse buttons the compositor maps to evdev `BTN_*`. */
        private const val MOUSE_BUTTON_MASK =
            MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY or
                MotionEvent.BUTTON_TERTIARY or MotionEvent.BUTTON_BACK or
                MotionEvent.BUTTON_FORWARD

        /** Idle gap after which a touchpad scroll gesture is considered over. */
        private const val SCROLL_STOP_DELAY_MS = 120L
    }
}
