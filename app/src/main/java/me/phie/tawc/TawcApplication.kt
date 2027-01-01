package me.phie.tawc

import android.app.Application
import android.util.Log
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.camera.CameraServer
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.install.BootstrapCache
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.RootfsTmpSweeper
import me.phie.tawc.install.TawcInstaller
import me.phie.tawc.ops.OperationsNotificationCenter
import me.phie.tawc.session.SessionService
import kotlin.concurrent.thread

/**
 * Process-wide entry point. Used for cheap startup chores that have no
 * UI and shouldn't block onCreate of the launcher / compositor:
 *
 *  - Sweep stale bootstrap-tarball cache entries — the OS only evicts
 *    `cacheDir` under storage pressure, so a 200 MB tarball can squat
 *    on disk for months without our own TTL ([BootstrapCache.sweepStale]).
 *  - Start the dev exec broker (debug builds only — [DevHooks]).
 *
 * Per-install `nativeLibraryDir` (which moves between APKs as
 * `/data/app/~~<hash>/...`) is resolved fresh in
 * [InstallationMethod.startInside] each entry, so there's nothing
 * persistent to refresh here.
 */
class TawcApplication : Application() {
    /** Night mode and wallpaper colours as last seen, to spot changes. */
    private var lastUiConfig = ""

    private fun uiConfigKey(c: android.content.res.Configuration): String {
        val accent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            getColor(android.R.color.system_accent1_500)
        } else {
            0
        }
        return "${c.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK}/$accent"
    }

    /** Android's dark mode or accent changed: Linux apps follow (notes/appearance.md). */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        KeyboardAndMouse.configurationChanged()
        val key = uiConfigKey(newConfig)
        if (key == lastUiConfig) return
        lastUiConfig = key
        me.phie.tawc.notify.LinuxAppearance.changed(this)
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything starts a thread, and never again.
        AppEnvironment.prepare(this)
        // Unlocked distros lock again once TAWC leaves the foreground.
        registerActivityLifecycleCallbacks(me.phie.tawc.lock.DistroLock.foregroundTracker)
        // Bind the SharedPreferences instance early so non-Activity
        // code (RootfsEnv on the broker thread, etc.) can read settings
        // without a Context handle. Cheap (memory-mapped pref file).
        Settings.init(this)
        Screens.init(this)
        me.phie.tawc.ui.ThemeMode.apply()
        // Start the per-op notification center before any service can
        // register an Operation. The center is the single owner of the
        // `tawc-operations` notification channel and the
        // OperationsRegistry → notification fan-out — see
        // me.phie.tawc.ops package KDoc.
        OperationsNotificationCenter.start(this)
        // Before anything can spawn into a rootfs.
        SessionService.install(this)
        me.phie.tawc.session.Capture.init(this)
        me.phie.tawc.zerotier.ZeroTier.init(this)
        AudioStack.init(this)
        me.phie.tawc.notify.SessionBus.init(this)
        me.phie.tawc.notify.LinuxNotifications.init(this)
        me.phie.tawc.notify.LinuxMedia.init(this)
        me.phie.tawc.share.ScreenShares.init(this)
        me.phie.tawc.syncthing.Syncthing.init(this)
        me.phie.tawc.debloat.DebloatLink.init(this)
        me.phie.tawc.update.Updates.init(this)
        me.phie.tawc.battery.AppPower.init(this)
        // After ZeroTier, whose networks may be the way there.
        me.phie.tawc.folders.Folders.init(this)
        me.phie.tawc.syncthing.SyncthingService.install(this)
        // After ZeroTier: its networks are synced too (notes/sync.md).
        me.phie.tawc.sync.SyncEngine.init(this)
        me.phie.tawc.install.Distros.init(this)
        me.phie.tawc.launcher.AppLists.init(this)
        // A Syncthing still running when a TAWC screen first opens gets its
        // notification back; none is ever started here (notes/syncthing.md).
        // ZeroTier's Wi-Fi lists read the Wi-Fi's name while a screen is up.
        // Capture asks for the microphone and camera over the screen in front.
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                me.phie.tawc.syncthing.Syncthing.adoptRunningOnce()
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            // Android shows the Wi-Fi's name only while TAWC is on screen.
            override fun onActivityResumed(activity: android.app.Activity) {
                me.phie.tawc.zerotier.ZeroTier.onScreenResumed()
                me.phie.tawc.session.Capture.onActivityResumed(activity)
                me.phie.tawc.sync.SyncEngine.onScreenResumed()
                me.phie.tawc.folders.Folders.onScreenResumed()
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                me.phie.tawc.zerotier.ZeroTier.onScreenPaused()
                me.phie.tawc.session.Capture.onActivityPaused(activity)
            }
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        lastUiConfig = uiConfigKey(resources.configuration)
        // Linux apps follow Android's timezone (notes/installation.md "Timezone").
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    val zone = intent.getStringExtra(android.content.Intent.EXTRA_TIMEZONE)
                        ?: java.util.TimeZone.getDefault().id
                    me.phie.tawc.install.LinuxTimezone.applyAll(context, zone)
                }
            },
            android.content.IntentFilter(android.content.Intent.ACTION_TIMEZONE_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        thread(name = "tawc-startup", isDaemon = true) {
            runCatching { me.phie.tawc.launcher.DefaultBrowser.syncComponent(this) }
                .onFailure { Log.w(TAG, "default browser state failed", it) }
            runCatching { me.phie.tawc.launcher.EntryShortcuts.refreshBuiltinPins(this) }
                .onFailure { Log.w(TAG, "refreshing pinned tiles failed", it) }
            // Wireless debugging doesn't stay on after a TAWC that ended with it.
            runCatching { me.phie.tawc.debloat.DebloatLink.tidyUp() }
                .onFailure { Log.w(TAG, "tidying up after the debloater failed", it) }
            runCatching { me.phie.tawc.apk.InstallJob.sweep(this) }
                .onFailure { Log.w(TAG, "deleting old app files failed", it) }
            runCatching { me.phie.tawc.battery.AppPower.resumeLeftovers() }
                .onFailure { Log.w(TAG, "continuing paused programs failed", it) }
            // Production ando broker (run Android commands from rootfs
            // guests; notes/ando.md). Per-distro: one listener per
            // ando-enabled install. All build types; alive whenever the
            // app process is. On this thread because touching
            // NativeBridge triggers its `System.loadLibrary` of the
            // large compositor .so, which shouldn't block onCreate.
            try {
                CompositorService.ensureActivation(this)
            } catch (t: Throwable) {
                Log.w(TAG, "compositor activation start failed", t)
            }
            try {
                val appPaths = AppPaths.from(this)
                appPaths.shareDir.mkdirs()
                // Unlink the single shared ando socket older versions
                // bound here (before ando went per-distro).
                appPaths.legacyAndoSocket.delete()
                runCatching { me.phie.tawc.install.DriverCode.prepare(appPaths.shareDir) }
                    .onFailure { Log.w(TAG, "driver code folder failed", it) }
                AndoBrokers.refresh(this)
            } catch (t: Throwable) {
                Log.w(TAG, "ando broker start failed", t)
            }
            me.phie.tawc.battery.BrowserLink.start(this)
            try {
                CameraServer.refresh(this)
            } catch (t: Throwable) {
                Log.w(TAG, "camera server start failed", t)
            }
            // Game controllers for Linux apps (notes/gamepads.md).
            try {
                me.phie.tawc.gamepad.Gamepads.start(this)
            } catch (t: Throwable) {
                Log.w(TAG, "gamepad broker start failed", t)
            }
            try {
                val n = BootstrapCache(this).sweepStale()
                if (n > 0) Log.i(TAG, "Bootstrap cache: evicted $n stale entries")
            } catch (t: Throwable) {
                Log.w(TAG, "Bootstrap cache sweep failed", t)
            }
            // Refresh TAWC-installed files in every existing rootfs
            // when the app version stamp has changed since the last
            // install/refresh. No-op on cold app starts that follow a
            // run with the same `versionCode + lastUpdateTime` pair
            // (see CompositorService.currentExtractStamp). Per-rootfs
            // failures are logged and toasted inside [installAll].
            try {
                TawcInstaller.installAll(this, InstallationStore(this))
            } catch (t: Throwable) {
                Log.w(TAG, "TawcInstaller.installAll failed", t)
            }
            // Age-sweep every install's flash-backed /tmp (no init in
            // the rootfs means nothing else ever clears it). See
            // [RootfsTmpSweeper] for the design constraints.
            try {
                RootfsTmpSweeper.sweepAll(InstallationStore(this))
            } catch (t: Throwable) {
                Log.w(TAG, "rootfs /tmp sweep failed", t)
            }
            runCatching { me.phie.tawc.launcher.EntryShortcuts.redrawPins(this) }
                .onFailure { Log.w(TAG, "drawing pinned icons again failed", it) }
        }
        // Dev-only exec broker and its action handlers. [DevHooks] has
        // two implementations at the same FQCN — the real one in
        // `src/debug/java`, an empty one in `src/release/java` — so the
        // broker isn't in the release APK at all. See notes/exec-broker.md.
        DevHooks.start(this)
    }

    companion object {
        private const val TAG = "tawc-install"
    }
}
