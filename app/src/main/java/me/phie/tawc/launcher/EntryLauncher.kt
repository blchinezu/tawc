package me.phie.tawc.launcher

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.MainActivity
import me.phie.tawc.R
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.compositor.CompositorActivity
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.LibhybrisInstallProvider
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.RootfsEnv
import me.phie.tawc.install.Sh
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.UserRootfsSession
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.levels.Levels
import me.phie.tawc.levels.RunChoices
import me.phie.tawc.pages.Route
import me.phie.tawc.syncthing.SyncthingActivity
import me.phie.tawc.syncthing.SyncthingPage
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.terminal.TerminalPane
import me.phie.tawc.terminal.TerminalWindow
import me.phie.tawc.terminal.TerminalWindows

/**
 * Shared fire-and-forget dispatch of a launcher entry into its rootfs —
 * the single point every launch surface goes through (the home
 * screen's tiles and pinned shortcuts via [ShortcutLaunchActivity]).
 *
 * `Terminal=true` entries on tawcroot installs open a terminal window of
 * their own ([TerminalWindows]) with the entry's
 * Exec as its command instead of a headless spawn — a CLI program run
 * to /dev/null would be invisible. The terminal is tawcroot-only, so
 * proot/chroot keep the headless launch with a logcat warn; those
 * methods are debug-only. The Terminal tile opens a plain shell the same
 * way, an old Update packages pin starts a [Run] and shows its page.
 *
 * GUI entries open their window's task at once: a [CompositorActivity]
 * splash whose host is reserved for the program's first window
 * ([LaunchRegistry], notes/launcher.md "Launch splash"). The program's
 * stdout/stderr feed the splash's log view until a window matches, and
 * are drained for the program's whole lifetime after that — a full pipe
 * would block it.
 *
 * No `setsid -f` detach: under proot's `--kill-on-exit` the detached
 * child gets SIGKILLed when the launcher bash exits, so the app dies
 * before it ever opens a Wayland window. Letting runInside block for
 * the program's whole lifetime is the correct behaviour anyway — the
 * program needs the JVM alive for the compositor's Wayland socket, so
 * there's nothing to gain from detaching.
 *
 * Spawn failures (the fail-closed bind IOException from startInside)
 * go to the splash's log view, or, with no splash up, to
 * [LaunchErrorActivity] started from the application context.
 */
object EntryLauncher {

    private const val TAG = "tawc-launcher"

    /**
     * Process-wide scope for fire-and-forget launches. Outlives the
     * launching Activity so closing it doesn't tear down the program
     * the user just started. [SupervisorJob] keeps one failed launch
     * from cancelling sibling launches. [UserRootfsSession.runInside]
     * blocks until the program exits, so each launch pins one IO
     * thread for the program's lifetime.
     */
    private val LAUNCH_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What a stored (install id, entry id) points at now. */
    internal sealed interface Found {
        class Entry(val inst: Installation, val entry: LauncherEntry) : Found
        /** The distro is there but can't start anything now. */
        class NotReady(val message: String) : Found
        /** The distro or the entry no longer exists. */
        class Gone(val message: String) : Found
    }

    /**
     * Resolve [desktopId] of [installId], as stored by a pinned shortcut
     * or [DefaultBrowser]: the entry comes from a fresh rootfs scan, so it
     * follows `.desktop` edits. Blocking.
     */
    internal fun find(appContext: Context, installId: String, desktopId: String): Found {
        // Pinned-shortcut extras are the app's least-trusted input
        // (the system replays them across updates); reject a malformed
        // id before it reaches File(baseDir, id) path construction.
        val inst = if (Installation.isValidId(installId)) InstallationStore(appContext).load(installId) else null
        if (inst == null) return Found.Gone(appContext.getString(R.string.launcher_installation_not_found, installId))
        if (inst.state != Installation.State.READY) {
            return Found.NotReady(appContext.getString(R.string.shortcut_install_not_ready, inst.state.name.lowercase()))
        }
        val entry = LauncherEntry.Builtin.fromId(desktopId)?.takeIf { it.pinnable }
            ?.let { LauncherEntry.builtinIn(appContext, inst, it) }
            ?: LauncherEntry.find(appContext, inst, desktopId)
            ?: return Found.Gone(appContext.getString(R.string.shortcut_entry_gone))
        return Found.Entry(inst, entry)
    }

    /**
     * Fire-and-forget launch of [entry] in [inst]'s rootfs. One
     * with an open window brings that window forward instead, unless
     * [newWindow] (the tile's long-press "New window"). [link] is an
     * argument for a browser ([DefaultBrowser.webLink]); a running one gets
     * it too, and opens it the way its own settings say (a new tab).
     * [login] goes with a website ([WebApps.Login]). [inBrowser]: a website
     * opens as a page of its browser's normal window. [beside]: in the half
     * next to TAWC's home ([me.phie.tawc.SplitScreen]). Returns what still has
     * to look something up before it opens a window: a caller without a
     * screen of its own stays until that is done, since Android lets only
     * a visible app open one.
     */
    internal fun launch(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        newWindow: Boolean = false,
        link: String? = null,
        login: WebApps.Login? = null,
        inBrowser: Boolean = false,
        beside: Boolean = false,
    ): Job? {
        val method = InstallationMethod.forKey(appContext, inst.method)
        if (method == null) {
            // E.g. a proot install opened by a release build (which
            // ships tawcroot only). A silent return here reads as a
            // dead tap; say what's wrong instead.
            Log.w(TAG, "launch ${entry.id}: method '${inst.method}' not in this build")
            LaunchErrorActivity.start(
                appContext,
                appContext.getString(R.string.launcher_launch_failed_title, entry.name.ifEmpty { entry.id }),
                appContext.getString(R.string.launcher_method_unavailable, inst.method),
            )
            return null
        }
        // A locked distro or tile asks first, unless something of it runs (notes/distro-lock.md).
        val tile = me.phie.tawc.lock.DistroLock.Tile(entry.id, entry.name.ifEmpty { entry.id }, opensDatabases(entry))
        if (!me.phie.tawc.lock.DistroLock.allows(appContext, inst, tile)) {
            me.phie.tawc.lock.DistroLock.runWhenUnlocked(appContext, inst, tile) {
                launch(appContext, inst, entry, newWindow, link, login, inBrowser, beside)
            }
            return null
        }
        // These start nothing in the distro, so its networks can wait.
        entry.builtin?.takeIf { it.opensScreen }?.let {
            launchBuiltin(appContext, inst, entry, it, method)
            return null
        }
        val opensTerminal = method is TawcrootMethod &&
            (entry.builtin == LauncherEntry.Builtin.TERM || (entry.builtin == null && entry.terminal))
        if (opensTerminal && !newWindow && link == null && TerminalWindows.bringForward(appContext, inst.id, entry.id, beside)) return null
        val running = !newWindow && !opensTerminal && entry.builtin == null && !inBrowser &&
            bringForward(appContext, inst.id, entry.id, beside)
        if (running && link == null && login?.reload != true && !WebApps.hasMoved(appContext, inst.id, entry.id, entry.web)) {
            WebApps.fetchMissingIcon(appContext, inst, entry)
            return null
        }
        // ZeroTier networks first (notes/zerotier.md); runs again once connected.
        if (!me.phie.tawc.zerotier.ZeroTier.isReady(inst.id)) {
            me.phie.tawc.zerotier.ZtGate.runWhenConnected(appContext, inst.id) {
                launch(appContext, inst, entry, newWindow, link, login, inBrowser, beside)
            }
            return null
        }
        // Folders of other machines that its first program brings along (notes/remote-folders.md).
        var job: Job? = null
        me.phie.tawc.folders.FolderGate.runFirst(appContext, inst) {
            job = start(appContext, inst, entry, method, opensTerminal, running, link, login, inBrowser, beside)
        }
        return job
    }

    /** The end of [launch], with everything asked and connected. */
    private fun start(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        method: InstallationMethod,
        opensTerminal: Boolean,
        running: Boolean,
        link: String?,
        login: WebApps.Login?,
        inBrowser: Boolean,
        beside: Boolean,
    ): Job? {
        if (opensTerminal) {
            openTerminal(appContext, inst, entry, link, beside)
            return null
        }
        val builtin = entry.builtin
        if (builtin != null) {
            launchBuiltin(appContext, inst, entry, builtin, method, inBrowser, beside)
            return null
        }
        if (entry.web != null) {
            return if (inBrowser) openInBrowser(appContext, inst, entry, login)
            else launchWeb(appContext, inst, entry, method, running, login, beside)
        }
        if (entry.terminal) Log.w(TAG, "terminal entry ${entry.id}: native terminal is tawcroot-only, running headless")
        val rootfs = InstallationStore(appContext).rootfsDir(inst.id).absolutePath
        if (running && link != null) {
            passLink(appContext, method, rootfs, entry, link)
            return null
        }
        launchGui(
            appContext,
            inst.id,
            method,
            rootfs,
            entry,
            run = Levels.forLaunch(inst, entry),
            link = link,
            beside = beside,
        )
        return null
    }

    /** A window with a plain shell for the Terminal tile, with the machine
     *  of an SSH tile, or with [entry]'s command. */
    private fun openTerminal(appContext: Context, inst: Installation, entry: LauncherEntry, link: String?, beside: Boolean) {
        val name = entry.name.ifEmpty { entry.id }
        val ssh = entry.builtin == null && LauncherStore(appContext).load(inst.id)?.fields(entry.id)?.ssh != null
        val command = when {
            ssh || entry.builtin != null -> null
            else -> TerminalPane.CommandTab(envPrefix(entry.env) + entry.exec + linkArg(link), name, graphicsFor(entry))
        }
        TerminalWindows.open(
            appContext,
            TerminalWindow(TerminalWindows.newId(), inst.id, entry.id, name, entry.iconPath, command, ssh),
            beside,
        )
    }

    /**
     * A website as an app ([WebApps]): its browser is looked up first, off
     * the main thread. With its window [open] on the address that isn't
     * right any more, the browser gets the other one, for the same window.
     */
    private fun launchWeb(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        method: InstallationMethod,
        open: Boolean,
        login: WebApps.Login?,
        beside: Boolean,
    ): Job =
        LAUNCH_SCOPE.launch {
            val plan = runCatching { WebApps.plan(appContext, inst, entry, login) }
                .onFailure { Log.w(TAG, "launch ${entry.id}: $it") }
                .getOrNull()
            if (plan == null) {
                noBrowser(appContext, entry)
                return@launch
            }
            val rootfs = InstallationStore(appContext).rootfsDir(inst.id).absolutePath
            WebApps.opened(inst.id, entry, plan)
            if (open && plan.sameWindow) {
                passLink(appContext, method, rootfs, plan.entry, null, plan.program)
            } else {
                withContext(Dispatchers.Main) {
                    launchGui(
                        appContext, inst.id, method, rootfs, plan.entry,
                        run = Levels.forLaunch(inst, entry, plan.from),
                        program = plan.program,
                        site = true,
                        beside = beside,
                    )
                }
            }
            WebApps.fetchMissingIcon(appContext, inst, entry)
        }

    /** The website [entry] as a page of its browser's normal window, like a
     *  link from Android ([launch] with a link). */
    private fun openInBrowser(appContext: Context, inst: Installation, entry: LauncherEntry, login: WebApps.Login?): Job =
        LAUNCH_SCOPE.launch {
            val web = entry.web!!
            val browser = WebApps.browserFor(appContext, inst, web.browser) ?: return@launch noBrowser(appContext, entry)
            val link = runCatching { login?.link?.invoke() }.getOrNull() ?: web.address(WebApps.onVpn(appContext, inst.id))
            withContext(Dispatchers.Main) { launch(appContext, inst, browser, link = link) }
        }

    private fun noBrowser(appContext: Context, entry: LauncherEntry) = LaunchErrorActivity.start(
        appContext,
        appContext.getString(R.string.launcher_launch_failed_title, entry.name),
        appContext.getString(R.string.web_no_browser),
    )

    /**
     * Send the open window of the website [id] to the address that is right
     * now, if that is another one ([WebApps.follow]). The window isn't
     * raised: it is on screen, maybe beside the one in use. Nothing happens
     * where that would open a second window (Chromium, or another browser
     * picked since): the next tap on the tile does that.
     */
    internal suspend fun moveSite(appContext: Context, installId: String, id: String) = withContext(Dispatchers.IO) {
        val web = LauncherStore(appContext).load(installId)?.shortcuts?.get(id)?.web
        if (!WebApps.hasMoved(appContext, installId, id, web)) return@withContext
        val found = find(appContext, installId, id) as? Found.Entry ?: return@withContext
        val method = InstallationMethod.forKey(appContext, found.inst.method) ?: return@withContext
        val plan = runCatching { WebApps.plan(appContext, found.inst, found.entry, raise = false) }.getOrNull()
        if (plan == null || !plan.sameWindow || plan.browser != WebApps.browserOf(installId, id)) return@withContext
        WebApps.opened(installId, found.entry, plan)
        val rootfs = InstallationStore(appContext).rootfsDir(installId).absolutePath
        passLink(appContext, method, rootfs, plan.entry, null, plan.program, raise = false)
    }

    /**
     * Open [link] in the running browser [entry], whose window is already
     * coming forward: running its command again hands the link to the
     * running instance, so there is no splash. The token lets it raise the
     * window it opened the link in, should that be another one. Without a
     * [link] the command itself names the page ([launchWeb]). [program] is
     * what the notification calls it. Without [raise] nobody asked for it,
     * so an error is only logged.
     */
    private fun passLink(
        appContext: Context,
        method: InstallationMethod,
        rootfs: String,
        entry: LauncherEntry,
        link: String?,
        program: String = entry.name,
        raise: Boolean = true,
    ) {
        LAUNCH_SCOPE.launch {
            try {
                val token = if (raise) NativeBridge.nativeNotificationToken(0) else null
                val gpu = gpuRouteFor(appContext, entry, rootfs)
                val proc = UserRootfsSession.startInside(
                    appContext, method, rootfs, guiCommand(entry.exec, token, entry.env, link, gpu),
                    backendFor(gpu, entry),
                    label = program.ifEmpty { null },
                )
                MethodRunHelper.collectProcess(proc, onLine = null, keepOutput = false)
            } catch (e: Exception) {
                Log.w(TAG, "link for ${entry.id}: $e")
                if (!raise) return@launch
                LaunchErrorActivity.start(
                    appContext,
                    appContext.getString(R.string.open_link_failed_title),
                    e.message ?: e.javaClass.simpleName,
                )
            }
        }
    }

    /**
     * Bring the most recently used window of a running [desktopId] to the
     * front, one on the display in use before others. False if it has none
     * (or its task is gone): launch it.
     */
    private fun bringForward(appContext: Context, installId: String, desktopId: String, beside: Boolean): Boolean =
        hosts(installId, desktopId).sortedByDescending(Screens::isHere)
            .any { NativeBridge.moveActivityToFront(appContext, it, beside) }

    /** Whether [desktopId] has an open window, or is about to. */
    fun isRunning(installId: String, desktopId: String): Boolean =
        TerminalWindows.isOpen(installId, desktopId) || hasWindow(installId, desktopId)

    /** [isRunning], but for terminals. */
    fun hasWindow(installId: String, desktopId: String): Boolean = hosts(installId, desktopId).isNotEmpty()

    private fun hosts(installId: String, desktopId: String): List<String> {
        val launches = LaunchRegistry.all().map {
            RunningApp.LaunchRef(it.id, it.installId, it.desktopId, RunningApp.isLive(it.state.value))
        }
        return RunningApp.hosts(launches, NativeBridge.openWindows(), installId, desktopId)
    }

    /**
     * Relaunch a failed [launch]'s entry from its splash, first storing
     * [graphics] as the entry's Graphics choice (null clears it, and the
     * old GPU checkbox with it). Errors open [LaunchErrorActivity], like a
     * stale pin.
     */
    fun relaunch(appContext: Context, launch: Launch, graphics: GraphicsChoice?) {
        // Syncthing's page needs a new login link.
        SyncthingPage.installOf(launch.installId, launch.desktopId)?.let { id ->
            Screens.start(appContext, SyncthingActivity.intent(appContext, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        LAUNCH_SCOPE.launch {
            val error = runCatching {
                val inst = InstallationStore(appContext).load(launch.installId)
                    ?: return@runCatching appContext.getString(R.string.launcher_installation_not_found, launch.installId)
                if (graphics != launch.graphics) {
                    LauncherStore(appContext).update(inst.id) { store, _ ->
                        store.withField(launch.desktopId, "graphics", graphics?.key)
                            .withField(launch.desktopId, "zinkGpu", null)
                    }
                }
                val entry = LauncherEntry.find(appContext, inst, launch.desktopId)
                    ?: return@runCatching appContext.getString(R.string.shortcut_entry_gone)
                withContext(Dispatchers.Main) {
                    EntryLauncher.launch(appContext, inst, entry, newWindow = true, link = launch.link)
                }
                null
            }.getOrElse { it.message ?: it.javaClass.simpleName }
            if (error != null) {
                Log.w(TAG, "relaunch ${launch.desktopId}: $error")
                LaunchErrorActivity.start(
                    appContext,
                    appContext.getString(R.string.launcher_launch_failed_title, launch.name),
                    error,
                )
            }
        }
    }

    /** Its window can ask for KeePassXC's saved databases (notes/keepassxc.md). */
    private fun opensDatabases(entry: LauncherEntry) =
        entry.builtin == null && entry.web == null && !entry.terminal && me.phie.tawc.keepass.KeePassXc.runs(entry.exec)

    /** GUI launch behind a splash; returns its [Launch] (for the dev broker). */
    internal fun launchGui(
        appContext: Context,
        installId: String,
        method: InstallationMethod,
        rootfs: String,
        entry: LauncherEntry,
        timeoutMs: Long = LaunchRegistry.DEFAULT_TIMEOUT_MS,
        run: RunChoices = RunChoices(),
        link: String? = null,
        /** What the notification calls it: a website runs in its browser, which stays for others. */
        program: String = entry.name,
        site: Boolean = false,
        beside: Boolean = false,
    ): Launch {
        val name = entry.name.ifEmpty { entry.id }
        // The first program of a distro waits for its session bus, so that
        // starts now, next to the splash and the compositor.
        if (me.phie.tawc.zerotier.ZeroTier.isReady(installId)) {
            me.phie.tawc.notify.SessionBus.prepare(method, rootfs)
        }
        val chromium = lazy { !entry.terminal && ChromiumVulkan.isChromiumFamily(File(rootfs), entry.exec) }
        val scale = lazy { me.phie.tawc.battery.WindowScale.load(appContext, installId, entry.id) }
        LAUNCH_SCOPE.launch { runCatching { scale.value; chromium.value } }
        val screen = Screens.inUse()
        val launch = LaunchRegistry.create(
            installId, entry.id, name, entry.iconPath, entry.terminal,
            lazy { choiceFor(entry, chromium.value) }, chromium,
            timeoutMs, run.pointer, run.fullscreen, link, run.keyboardAtStart == true, scale, screen, site, opensDatabases(entry),
        )
        // The splash starts fullscreen too; the compositor hears it from
        // the reservation, before the window can map.
        if (run.fullscreen == StartFullscreen.APP) NativeBridge.presetActivityFullscreen(launch.id)
        val splash = runCatching { Screens.start(appContext, CompositorActivity.windowIntent(appContext, launch.id), beside) }
            .onFailure { Log.w(TAG, "launch ${entry.id}: no splash: $it") }
            .isSuccess
        if (splash) CompositorService.startEarly(appContext) else LaunchRegistry.release(launch.id)
        LAUNCH_SCOPE.launch {
            val token = if (splash) LaunchRegistry.reserve(appContext, launch) else null
            if (launch.swiped) return@launch
            if (token == null) LaunchRegistry.dispatch(launch.id, LaunchEvent.Detached)
            val gpu = gpuRouteFor(appContext, entry, rootfs, chromium.value)
            // Stays on for the process: see render.rs WAIT_FRAME_FENCE.
            if (gpu == GpuRoute.ZINK) NativeBridge.nativeSetWaitFrameFence(true)
            val proc = try {
                // The user's own variables win.
                val env = RootfsEnv.javaScale(scale.value.guiOn(screen)) + entry.env
                UserRootfsSession.startInside(
                    appContext, method, rootfs, guiCommand(entry.exec, token, env, link, gpu),
                    backendFor(gpu, entry),
                    label = program.ifEmpty { null },
                )
            } catch (e: Exception) {
                Log.w(TAG, "launch ${entry.id}: $e")
                val message = e.message ?: e.javaClass.simpleName
                if (token != null && launch.attached) {
                    LaunchRegistry.dispatch(launch.id, LaunchEvent.Failed(message))
                } else {
                    LaunchRegistry.dispatch(launch.id, LaunchEvent.Detached)
                    LaunchErrorActivity.start(
                        appContext,
                        appContext.getString(R.string.launcher_launch_failed_title, name),
                        message,
                    )
                }
                return@launch
            }
            // startInside's spawn calls setsid() itself (tawcroot -s), so
            // the session id is the pid.
            val sid = MethodRunHelper.pidOf(proc)
            if (token != null && sid > 0) NativeBridge.nativeUpdateLaunch(launch.id, sid, false)
            runCatching { me.phie.tawc.apps.AppUpkeep.afterLaunch(appContext, installId, method, rootfs, proc) }
                .onFailure { Log.w(TAG, "upkeep: $it") }
            me.phie.tawc.sync.SyncEngine.opened(installId)
            val code = runCatching {
                MethodRunHelper.collectProcess(proc, launch::appendLog, keepOutput = false).exitCode
            }.getOrElse { -1 }
            if (token != null) NativeBridge.nativeUpdateLaunch(launch.id, sid, true)
            val alive = sid > 0 && LaunchRegistry.sessionAlive(sid)
            LaunchRegistry.dispatch(launch.id, LaunchEvent.Exited(code, alive))
        }
        return launch
    }

    /**
     * Shell for a headless GUI launch. Chromium-family apps (Chromium,
     * Chrome, ChatGPT, Electron) refuse to run as root without
     * `--no-sandbox`, and their sandbox can't come up here anyway; only
     * Electron reads `ELECTRON_DISABLE_SANDBOX`. So resolve argv0 in the
     * guest and append the flag ([NO_SANDBOX]) when the real binary sits next to
     * `chrome_100_percent.pak`, or `/usr/lib/<name>/` holds one (distro
     * chromium wrappers). The entry's [vars] are exported first; [link]
     * goes last, where browsers' own Exec lines have `%u`.
     *
     * [gpu] is the program's per-program GPU route ([gpuRouteFor]).
     * [GpuRoute.CHROMIUM_VULKAN] puts a Chromium-family app on ANGLE over
     * Vulkan with Vulkan compositing ([CHROMIUM_VULKAN_FLAGS]) on X11
     * ozone, with libhybris's X11 Vulkan platform and the LD_AUDIT library
     * that hands it libhybris's libvulkan instead of its own
     * ([ChromiumVulkan]); when either is missing in the guest, or Exec
     * picks another ozone platform, it starts as before. On X11 its text
     * fields get the on-screen keyboard through TAWC's GTK module
     * (`GTK_IM_MODULE=tawc` for every program, [X11InputMethod]). That route skips the
     * guest probe: [gpuRouteFor] already found the program Chromium-family,
     * or the user picked Vulkan for it ([GraphicsChoice.Vulkan]), which
     * also covers programs the probe misses (a shared Electron started by
     * a script, as Arch's `code-oss`).
     * [GpuRoute.ZINK] selects libhybris's X11-capable Vulkan platform when
     * this libhybris has it (notes/gpu-programs.md).
     */
    internal fun guiCommand(
        exec: String,
        activationToken: String? = null,
        vars: Map<String, String> = emptyMap(),
        link: String? = null,
        gpu: GpuRoute = GpuRoute.NONE,
    ): String {
        val tail = "${linkArg(link)} </dev/null 2>&1"
        val gpuEnv = when (gpu) {
            GpuRoute.ZINK -> "_tawc_vkx=; if [ -e $X11_VK_PLATFORM ]; then _tawc_vkx=1; export HYBRIS_VULKANPLATFORM=x11; fi; "
            GpuRoute.CHROMIUM_VULKAN ->
                "_tawc_vkx=; if [ -e $X11_VK_PLATFORM ] && [ -e ${ChromiumVulkan.GUEST_AUDIT} ]; then _tawc_vkx=1; fi; "
            GpuRoute.NONE -> ""
        }
        val env = envPrefix(vars) + gpuEnv + (activationToken?.let {
            val t = Sh.quote(it)
            "export XDG_ACTIVATION_TOKEN=$t DESKTOP_STARTUP_ID=$t; "
        } ?: "")
        // Probe the program, not a leading `env K=V` in a packaged Exec.
        val command = DesktopEntryFile.splitExec(exec).command
        val argv0 = execArgv0(command) ?: return "$env$exec$tail"
        val pak = "chrome_100_percent.pak"
        val ozone = Regex("--ozone-platform(?:-hint)?=(\\S+)", RegexOption.IGNORE_CASE).find(exec)?.groupValues?.get(1)
        val gpuChromium = if (gpu == GpuRoute.CHROMIUM_VULKAN && (ozone == null || ozone.equals("x11", true))) {
            val x11 = (if (ozone == null) " --ozone-platform=x11" else "") +
                if (exec.contains("disable-high-precision-scrolling")) "" else " --disable-high-precision-scrolling"
            " [ -n \"\$_tawc_vkx\" ] && { export HYBRIS_VULKANPLATFORM=x11 LD_AUDIT=${ChromiumVulkan.GUEST_AUDIT};" +
                " _tawc_ns=\"\$_tawc_ns $CHROMIUM_VULKAN_FLAGS$x11\" _tawc_f=$CHROMIUM_VULKAN_FEATURES\${_tawc_f:+,\$_tawc_f}; };"
        } else {
            ""
        }
        val chromium = if (gpu == GpuRoute.CHROMIUM_VULKAN) {
            ":"
        } else {
            "_p=$(command -v -- ${Sh.quote(argv0)}) && " +
                "_p=$(readlink -f -- \"\$_p\") && " +
                "{ [ -e \"\${_p%/*}/$pak\" ] || [ -e \"/usr/lib/\${_p##*/}/$pak\" ]; }"
        }
        val name = argv0.substringAfterLast('/')
        val probe = "_tawc_ns=; if $chromium; then _tawc_ns=\"$NO_SANDBOX\" _tawc_f=;${locationFeature(argv0, name)}$gpuChromium" +
            " [ -z \"\$_tawc_f\" ] || { ${ownFeatures(command, name)} _tawc_ns=\"\$_tawc_ns --enable-features=\${_o:+\$_o,}\$_tawc_f\"; };" +
            " $CLEAR_CHROMIUM_LOCKS fi; "
        // Behind a closing "--" (Arch's Signal) they would be taken for files.
        val program = exec.trimEnd().removeSuffix(" --")
        val dashes = if (exec.trimEnd() == program) "" else " --"
        return "$env$probe$program \$_tawc_ns$dashes$tail"
    }

    /** `--no-sandbox`, and `--test-type`, which keeps Chromium from
     *  warning about it in an infobar ("unsupported command-line flag").
     *  It also skips its other startup infobars (default browser, API
     *  keys, session restore); Electron ignores it. */
    internal const val NO_SANDBOX = "--no-sandbox --test-type"

    /** Makes websites learn the location from TAWC's portal
     *  (notes/location.md); on Linux, Chromium leaves that off. */
    internal const val CHROMIUM_LOCATION = "LocationProviderManager:LocationProviderManagerMode/PlatformOnly"

    /** Older ones crash when a website asks (crrev.com/c/8780936). */
    private const val CHROMIUM_LOCATION_SINCE = 162

    private val CHROMIUM_BROWSER = Regex("chromium(-browser)?|(google-)?chrome(-(stable|beta|unstable))?")

    /** Only for browsers: another program may not know `--version` and start. */
    private fun locationFeature(argv0: String, name: String): String =
        if (!CHROMIUM_BROWSER.matches(name)) "" else {
            " _v=\$(${Sh.quote(argv0)} --version 2>/dev/null); _v=\${_v%%.*};" +
                " [ \"\${_v##* }\" -ge $CHROMIUM_LOCATION_SINCE ] 2>/dev/null && _tawc_f=$CHROMIUM_LOCATION;"
        }

    private const val FEATURE = "[A-Za-z0-9_,:/.<-]"

    /** Sets `_o` to the features the user turned on for the Chromium [name]:
     *  in its [command], or in the files that Debian's and Arch's read. Only
     *  the last `--enable-features` counts, and TAWC's comes last. */
    private fun ownFeatures(command: String, name: String): String {
        Regex("--enable-features=($FEATURE+)").findAll(command).lastOrNull()?.let { return "_o='${it.groupValues[1]}';" }
        return "_o=\$(sed -n 's|^[^#]*--enable-features=\\($FEATURE*\\).*|\\1|p' " +
            "\"\${XDG_CONFIG_HOME:-\$HOME/.config}\"/${Sh.quote("$name-flags.conf")}" +
            (if (name == "chromium") " /etc/chromium.d/*" else "") + " 2>/dev/null | tail -n 1);"
    }

    /** Drops profile locks (`SingletonLock -> <hostname>-<pid>`) left under
     *  another hostname: before 1.41 it was `localhost`, and an import or an
     *  edit of `/etc/hostname` changes it too. Chromium takes such a lock for
     *  another computer's and asks instead of starting. Under its own name,
     *  or with that process alive, it decides itself. */
    private const val CLEAR_CHROMIUM_LOCKS =
        "for _l in \"\${XDG_CONFIG_HOME:-\$HOME/.config}\"/*/SingletonLock \"\${XDG_CONFIG_HOME:-\$HOME/.config}\"/*/*/SingletonLock; do " +
            "_o=\$(readlink -- \"\$_l\") && [ \"\${_o%-*}\" != \"\$(uname -n)\" ] && ! kill -0 \"\${_o##*-}\" 2>/dev/null && rm -f -- \"\$_l\"; done;"

    /** How a launch draws beyond its backend ([gpuRouteFor]). */
    internal enum class GpuRoute { NONE, CHROMIUM_VULKAN, ZINK }

    /** Chromium-family flags on [GpuRoute.CHROMIUM_VULKAN]: ANGLE on Vulkan,
     *  and Vulkan compositing, whose X11 swapchain needs no EGL config.
     *  ANGLE's own X11 window configs carry only the root visual, which
     *  never matches the ARGB visual Chromium picks under TAWC's
     *  compositing window manager, so GL compositing falls back to software. */
    internal const val CHROMIUM_VULKAN_FLAGS =
        "--use-gl=angle --use-angle=vulkan --touch-events=enabled"

    private const val CHROMIUM_VULKAN_FEATURES = "Vulkan,VulkanFromANGLE,DefaultANGLEVulkan"

    /** libhybris's Vulkan platform with XCB/Xlib surfaces (Wayland too). */
    private const val X11_VK_PLATFORM = "${LibhybrisInstallProvider.GUEST_PLUGIN_DIR}/vulkanplatform_x11.so"

    /** [entry]'s Graphics choice ([GraphicsChoice.of]); [chromium] is
     *  [ChromiumVulkan.isChromiumFamily] for its program. */
    internal fun choiceFor(entry: LauncherEntry, chromium: Boolean): GraphicsChoice? =
        GraphicsChoice.of(entry.graphics, entry.zinkGpu, chromium, Settings.graphicsBackend)

    /**
     * The route of [entry]'s launch (its "Graphics driver"). Vulkan,
     * picked or (no choice, [ChromiumVulkan.ON_BY_DEFAULT]) the default of
     * a Chromium-family program, takes [GpuRoute.CHROMIUM_VULKAN] where the
     * GPU has Vulkan 1.1. libhybris+zink takes [GpuRoute.ZINK] when
     * [ZinkGpu] says this APK, device and distro can; Zink is never a
     * default. Never for terminal entries. Otherwise the program launches
     * on its backend ([backendFor]).
     */
    internal fun gpuRouteFor(
        appContext: Context,
        entry: LauncherEntry,
        rootfs: String,
        chromium: Boolean = ChromiumVulkan.isChromiumFamily(File(rootfs), entry.exec),
    ): GpuRoute {
        if (entry.terminal) return GpuRoute.NONE
        val choice = choiceFor(entry, chromium)
        if (choice == GraphicsChoice.Vulkan || (choice == null && chromium && ChromiumVulkan.ON_BY_DEFAULT)) {
            // X11 ozone: the on-screen keyboard comes through TAWC's GTK
            // module, which SessionBus.ensure keeps installed.
            if (ChromiumVulkan.supported(appContext) && ChromiumVulkan.install(appContext)) {
                return GpuRoute.CHROMIUM_VULKAN
            }
            if (choice != null) Log.w(TAG, "gpu: ${entry.id} runs without Vulkan (the GPU has no Vulkan 1.1)")
            return GpuRoute.NONE
        }
        if (choice == GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS_ZINK)) {
            if (ZinkGpu.supported(appContext) && ZinkGpu.ready(File(rootfs))) return GpuRoute.ZINK
            Log.w(TAG, "gpu: ${entry.id} runs without Zink (no Vulkan 1.3, Zink build or distro Mesa EGL)")
        }
        return GpuRoute.NONE
    }

    /**
     * The backend a launch of [entry] on [gpu] spawns with: Zink on its
     * route; the distro's driver (null) for a Zink choice that can't run
     * here or for Vulkan; else [entry]'s backend choice.
     */
    internal fun backendFor(gpu: GpuRoute, entry: LauncherEntry): GraphicsBackend? =
        if (gpu == GpuRoute.ZINK) {
            GraphicsBackend.LIBHYBRIS_ZINK
        } else {
            graphicsFor(entry)?.takeIf { it != GraphicsBackend.LIBHYBRIS_ZINK }
        }

    private fun linkArg(link: String?): String = link?.let { " " + Sh.quote(it) } ?: ""

    /** First word of a desktop-entry Exec line (spec quoting), or null. */
    internal fun execArgv0(exec: String): String? {
        val s = exec.trimStart()
        if (s.isEmpty()) return null
        if (s[0] != '"') return s.takeWhile { !it.isWhitespace() }
        val out = StringBuilder()
        var i = 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> { out.append(s[i + 1]); i += 2 }
                c == '"' -> return out.toString().ifEmpty { null }
                else -> { out.append(c); i++ }
            }
        }
        return null
    }

    /** `export K='V' …; ` for [vars], or empty. Names that aren't
     *  valid shell names are skipped. Applied before Exec, so a packaged
     *  Exec's own `env` prefix still has the last word. */
    internal fun envPrefix(vars: Map<String, String>): String {
        val ok = vars.filterKeys(DesktopEntryFile::isValidEnvName)
        if (ok.isEmpty()) return ""
        return "export " + ok.entries.joinToString(" ") { (k, v) -> "$k=${Sh.quote(v)}" } + "; "
    }

    /**
     * [entry]'s graphics override ([LauncherEntry.graphics]), or null
     * for its distro's driver, also when the stored backend isn't in
     * this build.
     */
    fun graphicsFor(entry: LauncherEntry): GraphicsBackend? = GraphicsBackend.fromKeyOrNull(entry.graphics)

    /** A tile that isn't a terminal window: one of TAWC's screens, or for an
     *  old Update packages pin the upgrade's page. */
    private fun launchBuiltin(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        builtin: LauncherEntry.Builtin,
        method: InstallationMethod,
        inBrowser: Boolean = false,
        beside: Boolean = false,
    ) {
        val exec = when (builtin) {
            // Only without tawcroot ([openTerminal]).
            LauncherEntry.Builtin.TERM -> null
            LauncherEntry.Builtin.UPDATE -> DistroRegistry.forInstallation(inst)?.upgradeCommand
            LauncherEntry.Builtin.TASKS -> {
                Screens.start(
                    appContext,
                    MainActivity.pageIntent(appContext, Route(Route.Kind.PROCESSES, inst.id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            }
            LauncherEntry.Builtin.DEBLOATER -> {
                Screens.start(
                    appContext,
                    me.phie.tawc.debloat.DebloaterActivity.intent(appContext, inst.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            }
            // Past the lock and ZeroTier gates: start it and open its page.
            LauncherEntry.Builtin.SYNCTHING -> {
                Screens.start(
                    appContext,
                    // MULTIPLE_TASK: from the notification, the activity that
                    // asked is still on top and would swallow this start.
                    me.phie.tawc.syncthing.SyncthingActivity.gatedIntent(appContext, inst.id, inBrowser, beside)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
                )
                return
            }
        }
        if (method !is TawcrootMethod || exec == null) {
            LaunchErrorActivity.start(
                appContext,
                appContext.getString(R.string.launcher_launch_failed_title, entry.name),
                appContext.getString(R.string.launcher_builtin_unavailable),
            )
            return
        }
        Handler(Looper.getMainLooper()).post {
            val run = Runs.start(appContext, inst.id, Run.Kind.UPDATE, appContext.getString(R.string.run_updating), exec)
                ?: return@post
            Screens.start(
                appContext,
                MainActivity.pageIntent(appContext, Route(Route.Kind.LOG, run.id.toString())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
