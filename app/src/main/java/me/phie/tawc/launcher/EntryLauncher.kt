package me.phie.tawc.launcher

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.MainActivity
import me.phie.tawc.PointerEmulation
import me.phie.tawc.R
import me.phie.tawc.compositor.CompositorActivity
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.Sh
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.UserRootfsSession
import me.phie.tawc.install.distro.DistroRegistry

/**
 * Shared fire-and-forget dispatch of a launcher entry into its rootfs —
 * the single point every launch surface goes through (the home
 * screen's [AppsPane] and pinned shortcuts via [ShortcutLaunchActivity]).
 *
 * `Terminal=true` entries on tawcroot installs open a new terminal tab
 * on the home screen ([MainActivity.commandIntent]) with the entry's
 * Exec as its command instead of a headless spawn — a CLI program run
 * to /dev/null would be invisible. The terminal is tawcroot-only, so
 * proot/chroot keep the headless launch with a logcat warn; those
 * methods are debug-only. The terminal built-ins (TAWC Term, Update
 * packages) open a tab the same way.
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
        val entry = LauncherEntry.Builtin.fromId(desktopId)?.takeIf { it.opensTerminal }
            ?.let { LauncherEntry.builtin(appContext, it) }
            ?: LauncherEntry.find(appContext, inst, desktopId)
            ?: return Found.Gone(appContext.getString(R.string.shortcut_entry_gone))
        return Found.Entry(inst, entry)
    }

    /**
     * Fire-and-forget launch of [entry] in [inst]'s rootfs. A GUI entry
     * with an open window brings that window forward instead, unless
     * [newWindow] (the tile's long-press "New window"). [link] is an
     * argument for a browser ([DefaultBrowser.webLink]); a running one gets
     * it too, and opens it the way its own settings say (a new tab).
     */
    fun launch(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        newWindow: Boolean = false,
        link: String? = null,
    ) {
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
            return
        }
        // The task manager starts nothing in the distro.
        if (entry.builtin == LauncherEntry.Builtin.TASKS) {
            launchBuiltin(appContext, inst, entry, LauncherEntry.Builtin.TASKS, method)
            return
        }
        val opensTab = entry.builtin != null || (entry.terminal && method is TawcrootMethod)
        val running = !newWindow && !opensTab && bringForward(appContext, inst.id, entry.id)
        if (running && link == null) return
        // ZeroTier networks first (plans/zerotier.md); runs again once connected.
        if (!me.phie.tawc.zerotier.ZeroTier.isReady(inst.id)) {
            me.phie.tawc.zerotier.ZtGate.runWhenConnected(appContext, inst.id) {
                launch(appContext, inst, entry, newWindow, link)
            }
            return
        }
        val builtin = entry.builtin
        if (builtin != null) {
            launchBuiltin(appContext, inst, entry, builtin, method)
            return
        }
        val graphics = graphicsFor(entry)
        if (entry.terminal) {
            if (method is TawcrootMethod) {
                val command = envPrefix(entry.env) + entry.exec + linkArg(link)
                appContext.startActivity(
                    MainActivity.commandIntent(appContext, inst.id, command, entry.name.ifEmpty { entry.id }, graphics)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            }
            Log.w(TAG, "terminal entry ${entry.id}: native terminal is tawcroot-only, running headless")
        }
        val rootfs = InstallationStore(appContext).rootfsDir(inst.id).absolutePath
        if (running && link != null) {
            passLink(appContext, method, rootfs, entry, graphics, link)
            return
        }
        launchGui(
            appContext,
            inst.id,
            method,
            rootfs,
            entry,
            graphics,
            pointerEmulation = pointerEmulationFor(entry),
            fullscreen = startFullscreenFor(entry),
            link = link,
        )
    }

    /**
     * Open [link] in the running browser [entry], whose window is already
     * coming forward: running its command again hands the link to the
     * running instance, so there is no splash. The token lets it raise the
     * window it opened the link in, should that be another one.
     */
    private fun passLink(
        appContext: Context,
        method: InstallationMethod,
        rootfs: String,
        entry: LauncherEntry,
        graphics: GraphicsBackend?,
        link: String,
    ) {
        LAUNCH_SCOPE.launch {
            try {
                val token = NativeBridge.nativeNotificationToken(0)
                val proc = UserRootfsSession.startInside(
                    appContext, method, rootfs, guiCommand(entry.exec, token, entry.env, link), graphics,
                )
                MethodRunHelper.collectProcess(proc, onLine = null, keepOutput = false)
            } catch (e: Exception) {
                Log.w(TAG, "link for ${entry.id}: $e")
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
     * front. False if it has none (or its task is gone): launch it.
     */
    private fun bringForward(appContext: Context, installId: String, desktopId: String): Boolean =
        hosts(installId, desktopId).any { NativeBridge.moveActivityToFront(appContext, it) }

    /** Whether [desktopId] has an open window, or is about to. */
    fun isRunning(installId: String, desktopId: String): Boolean = hosts(installId, desktopId).isNotEmpty()

    private fun hosts(installId: String, desktopId: String): List<String> {
        val launches = LaunchRegistry.all().map {
            RunningApp.LaunchRef(it.id, it.installId, it.desktopId, RunningApp.isLive(it.state.value))
        }
        return RunningApp.hosts(launches, NativeBridge.openWindows(), installId, desktopId)
    }

    /**
     * Relaunch a failed [launch]'s entry from its splash, first storing
     * [graphics] as the entry's override (null clears it). Errors open
     * [LaunchErrorActivity], like a stale pin.
     */
    fun relaunch(appContext: Context, launch: Launch, graphics: GraphicsBackend?) {
        LAUNCH_SCOPE.launch {
            val error = runCatching {
                val inst = InstallationStore(appContext).load(launch.installId)
                    ?: return@runCatching appContext.getString(R.string.launcher_installation_not_found, launch.installId)
                if (graphics != launch.graphics) {
                    LauncherStore(appContext).update(inst.id) { store, _ ->
                        store.withField(launch.desktopId, "graphics", graphics?.key)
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

    /** GUI launch behind a splash; returns its [Launch] (for the dev broker). */
    internal fun launchGui(
        appContext: Context,
        installId: String,
        method: InstallationMethod,
        rootfs: String,
        entry: LauncherEntry,
        graphics: GraphicsBackend?,
        timeoutMs: Long = LaunchRegistry.DEFAULT_TIMEOUT_MS,
        pointerEmulation: PointerEmulation? = null,
        fullscreen: StartFullscreen? = null,
        link: String? = null,
    ): Launch {
        val name = entry.name.ifEmpty { entry.id }
        val launch = LaunchRegistry.create(
            installId, entry.id, name, entry.iconPath, entry.terminal, graphics, timeoutMs, pointerEmulation,
            fullscreen, link,
        )
        // The splash starts fullscreen too; the compositor hears it from
        // the reservation, before the window can map.
        if (fullscreen == StartFullscreen.APP) NativeBridge.presetActivityFullscreen(launch.id)
        val splash = runCatching { appContext.startActivity(CompositorActivity.launchIntent(appContext, launch.id)) }
            .onFailure { Log.w(TAG, "launch ${entry.id}: no splash: $it") }
            .isSuccess
        if (!splash) LaunchRegistry.release(launch.id)
        LAUNCH_SCOPE.launch {
            val token = if (splash) LaunchRegistry.reserve(appContext, launch) else null
            if (token == null) LaunchRegistry.dispatch(launch.id, LaunchEvent.Detached)
            val proc = try {
                UserRootfsSession.startInside(
                    appContext, method, rootfs, guiCommand(entry.exec, token, entry.env, link), graphics,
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
     * guest and append the flag when the real binary sits next to
     * `chrome_100_percent.pak`, or `/usr/lib/<name>/` holds one (distro
     * chromium wrappers). The entry's [vars] are exported first; [link]
     * goes last, where browsers' own Exec lines have `%u`.
     */
    internal fun guiCommand(
        exec: String,
        activationToken: String? = null,
        vars: Map<String, String> = emptyMap(),
        link: String? = null,
    ): String {
        val tail = "${linkArg(link)} </dev/null 2>&1"
        val env = envPrefix(vars) + (activationToken?.let {
            val t = Sh.quote(it)
            "export XDG_ACTIVATION_TOKEN=$t DESKTOP_STARTUP_ID=$t; "
        } ?: "")
        // Probe the program, not a leading `env K=V` in a packaged Exec.
        val argv0 = execArgv0(DesktopEntryFile.splitExec(exec).command) ?: return "$env$exec$tail"
        val pak = "chrome_100_percent.pak"
        val probe = "_tawc_ns=; if _p=$(command -v -- ${Sh.quote(argv0)}) && " +
            "_p=$(readlink -f -- \"\$_p\") && " +
            "{ [ -e \"\${_p%/*}/$pak\" ] || [ -e \"/usr/lib/\${_p##*/}/$pak\" ]; }; " +
            "then _tawc_ns=--no-sandbox; fi; "
        return "$env$probe$exec \$_tawc_ns$tail"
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
     * for the global setting — also when the stored backend isn't in
     * this build.
     */
    fun graphicsFor(entry: LauncherEntry): GraphicsBackend? = GraphicsBackend.fromKeyOrNull(entry.graphics)

    /** [entry]'s pointer emulation override, or null for the global setting. */
    fun pointerEmulationFor(entry: LauncherEntry): PointerEmulation? =
        PointerEmulation.fromKeyOrNull(entry.pointer)

    /** How [entry]'s window starts, or null for a normal window. */
    fun startFullscreenFor(entry: LauncherEntry): StartFullscreen? =
        StartFullscreen.fromKeyOrNull(entry.fullscreen)

    /** A tile: a new terminal tab (a plain shell for Terminal, the
     *  upgrade for an old Update packages pin), or this distro's task
     *  manager. */
    private fun launchBuiltin(
        appContext: Context,
        inst: Installation,
        entry: LauncherEntry,
        builtin: LauncherEntry.Builtin,
        method: InstallationMethod,
    ) {
        val exec = when (builtin) {
            LauncherEntry.Builtin.TERM -> null
            LauncherEntry.Builtin.UPDATE -> DistroRegistry.forInstallation(inst)?.upgradeCommand
            LauncherEntry.Builtin.TASKS -> {
                appContext.startActivity(
                    me.phie.tawc.tasks.TaskManagerActivity.intent(appContext, inst.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            }
        }
        if (method !is TawcrootMethod || (builtin == LauncherEntry.Builtin.UPDATE && exec == null)) {
            LaunchErrorActivity.start(
                appContext,
                appContext.getString(R.string.launcher_launch_failed_title, entry.name),
                appContext.getString(R.string.launcher_builtin_unavailable),
            )
            return
        }
        val label = if (builtin == LauncherEntry.Builtin.TERM) null else entry.name
        appContext.startActivity(
            MainActivity.commandIntent(appContext, inst.id, exec, label).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
