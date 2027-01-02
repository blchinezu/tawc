package me.phie.tawc.notify

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Looper
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.BuildConfig
import me.phie.tawc.Settings
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.share.ScreenShares
import me.phie.tawc.location.PhoneLocation
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.Typing
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One D-Bus session bus per running distro (notes/notifications.md):
 * `dbus-daemon` with TAWC's config at guest `/tmp/bus`, where
 * [me.phie.tawc.install.RootfsEnv] points `DBUS_SESSION_BUS_ADDRESS`,
 * and TAWC's [NotificationServer] (when Linux notifications are on),
 * [SettingsPortal] (notes/appearance.md), [ScreenCastPortal]
 * (notes/screen-sharing.md), [GlobalShortcutsPortal] and
 * [RemoteDesktopPortal] (notes/shortcuts.md) connected to it from the app
 * side. It runs whatever the notification setting, except in test mode
 * ([Settings.sessionBus]).
 *
 * [ensure] starts it before a program starts (waiting for it off the
 * main thread, so the program finds the notification service at once),
 * [prepare] a little earlier still;
 * it stops once its distro has had nothing else running for two checks
 * in a row. It is a [GuestServices] entry, so it never counts as a
 * running program itself. Everything runs on one executor thread.
 */
internal object SessionBus {
    private const val TAG = "tawc"
    const val ADDRESS = "unix:path=/tmp/bus"
    private const val SOCKET = "tmp/bus"
    private const val GUEST_DIR = "/usr/share/tawc/dbus"
    private const val SCRIPT = "tawc-dbus.sh"
    /** tawc-dbus.sh's exit status when dbus-daemon isn't installed. */
    private const val EXIT_NOT_INSTALLED = 3
    private const val MISSING_RETRY_MS = 30_000L
    /** After a bus we couldn't talk to: don't hold up every start. */
    private const val FAILED_RETRY_MS = 10 * 60_000L
    /** How long a program start waits for the bus. */
    private const val WAIT_MS = 4_000L
    /** How long the bus gets to come up at all. */
    private const val CONNECT_TIMEOUT_MS = 10_000L
    /** Connecting again to a daemon that runs: it answers at once or not at all. */
    private const val RECONNECT_TIMEOUT_MS = 500L
    /** The daemon needs about 30 ms to listen, and the program waits for it. */
    private const val FAST_POLL_MS = 2L
    private const val FAST_POLLS = 150
    private const val SLOW_POLL_MS = 50L
    private const val IDLE_CHECK_MS = 60_000L
    /** A program may still be starting right after [ensure]. */
    private const val MIN_AGE_MS = 20_000L

    class Bus(
        val distroId: String,
        val rootfs: String,
        val proc: Process,
        val pid: Int,
        /** Tells this run apart from earlier ones (notification tags). */
        val generation: Long,
    ) {
        @Volatile var server: NotificationServer? = null
        @Volatile var portal: SettingsPortal? = null
        /** Last start or [ensure]: a program may be starting right after. */
        var lastUse = SystemClock.uptimeMillis()
        var idleRounds = 0
        val reconnectDelay = ReconnectDelay()
        var reconnect: ScheduledFuture<*>? = null
    }

    private lateinit var app: Context
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tawc-session-bus").apply { isDaemon = true }
    }

    // Written on the executor only.
    private val buses = ConcurrentHashMap<String, Bus>()
    /** distro -> (when, retry delay) after a bus failed to come up. */
    private val backoff = HashMap<String, Pair<Long, Long>>()
    /** Distros whose leftovers were looked for: only an earlier app process leaves any. */
    private val orphansStopped = HashSet<String>()
    private var idleTask: ScheduledFuture<*>? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /**
     * A program is starting in [rootfs]. Waits for the bus (a few
     * seconds at most) unless called on the main thread.
     */
    fun ensure(method: InstallationMethod, rootfs: String) {
        if (!::app.isInitialized || !Settings.sessionBus) return
        val distroId = distroOfRootfs(rootfs) ?: return
        val f = executor.submit { start(distroId, method, rootfs) }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runCatching { f.get(WAIT_MS, TimeUnit.MILLISECONDS) }
        }
    }

    /**
     * A program of [rootfs] is about to start: bring the bus up while the
     * rest is made ready, so that [ensure] has little left to wait for. Async.
     */
    fun prepare(method: InstallationMethod, rootfs: String) {
        if (!::app.isInitialized || !Settings.sessionBus) return
        val distroId = distroOfRootfs(rootfs) ?: return
        executor.execute {
            runCatching {
                // Before anything is spawned, as in UserRootfsSession.
                me.phie.tawc.compositor.CompositorService.ensureActivation(app)
                start(distroId, method, rootfs)
            }.onFailure { Log.w(TAG, "dbus: early start failed", it) }
        }
    }

    /** [ensure] for an install id (terminals know only that). Async. */
    fun ensureForInstall(id: String) {
        if (!::app.isInitialized || !Settings.sessionBus) return
        executor.execute {
            val store = InstallationStore(app)
            val inst = store.load(id) ?: return@execute
            val method = InstallationMethod.forKey(app, inst.method) ?: return@execute
            start(id, method, store.rootfsDir(id).absolutePath)
        }
    }

    /** The live server of [distroId]'s bus run [generation], if any. */
    fun server(distroId: String, generation: Long): NotificationServer? =
        buses[distroId]?.takeIf { it.generation == generation }?.server?.takeIf { it.isOpen }

    fun isRunning(distroId: String, generation: Long): Boolean = buses[distroId]?.generation == generation

    /**
     * Call [onCall] for every method call to a client run by one of [pids],
     * until closed: it is paused, and its caller waits for an answer. Null
     * if none of them is on the bus. Blocking; [onCall] runs on a thread of
     * its own.
     */
    fun watchCalls(distroId: String, pids: Set<Int>, onCall: () -> Unit): java.io.Closeable? {
        val bus = buses[distroId]?.takeIf { it.server?.isOpen == true } ?: return null
        val conn = open(File(bus.rootfs, SOCKET).path)
        fun ask(member: String, vararg args: String) = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS,
            member, "s".repeat(args.size), args.toList(), timeoutMs = 1_000,
        )[0]
        try {
            val clients = (ask("ListNames") as List<*>).map { it as String }.filter { it.startsWith(":") && it != conn.uniqueName }
            val watched = clients.filter { name ->
                runCatching { (ask("GetConnectionUnixProcessID", name) as Long).toInt() }.getOrNull() in pids
            }
            if (watched.isEmpty()) {
                conn.close()
                return null
            }
            // A monitor only listens; the bus drops it if it sends anything.
            conn.handler = { if (it.type == DBusMessage.METHOD_CALL) onCall() }
            conn.call(
                DBusConnection.BUS, DBusConnection.BUS_PATH, "org.freedesktop.DBus.Monitoring", "BecomeMonitor", "asu",
                listOf(watched.map { "type='method_call',destination='$it'" }, 0L), timeoutMs = 1_000,
            )
            return conn
        } catch (t: Throwable) {
            conn.close()
            throw t
        }
    }

    /** A connection of its own to [distroId]'s bus, for calls that may take long; the caller closes it. Null while there is no bus. Blocking. */
    fun connect(distroId: String): DBusConnection? {
        val bus = buses[distroId]?.takeIf { it.server?.isOpen == true } ?: return null
        return runCatching { open(File(bus.rootfs, SOCKET).path) }.getOrNull()
    }

    /** Linux notifications were turned on or off: take or drop the name. Async. */
    fun notificationsChanged(on: Boolean) {
        if (!::app.isInitialized) return
        executor.execute {
            for (b in buses.values) runCatching { b.server?.setOwnName(on) }
        }
    }

    /** Light / dark or the accent changed: running apps hear it from the portal. Async. */
    fun appearanceChanged() {
        if (!::app.isInitialized) return
        executor.execute {
            for (b in buses.values) runCatching { b.portal?.update() }
        }
    }

    /** Stop every bus (Exit). Async; the result says when it is done. */
    fun stopAll(): Future<*>? {
        if (!::app.isInitialized) return null
        return executor.submit { for (b in buses.values.toList()) stop(b) }
    }

    /**
     * Nothing else runs in any distro: stop every bus and wait, unless
     * something took a hold meanwhile (a program starting now has just
     * started its bus; the hold comes before [ensure]).
     */
    fun stopAllIfIdle() {
        if (!::app.isInitialized || buses.isEmpty()) return
        runCatching {
            executor.submit {
                if (SessionHolds.reasons.value.isEmpty()) for (b in buses.values.toList()) stop(b)
            }.get(10, TimeUnit.SECONDS)
        }.onFailure { Log.w(TAG, "dbus: stop failed", it) }
    }

    /** [distroId] is being closed or uninstalled. Async; the result says when it is done. */
    fun forget(distroId: String): Future<*>? {
        if (!::app.isInitialized) return null
        return executor.submit { buses[distroId]?.let { stop(it) } }
    }

    private fun start(distroId: String, method: InstallationMethod, rootfs: String) {
        // Every program start passes here: keep TAWC's GTK module in the
        // distro's GTK 3 module cache, which GTK updates rewrite
        // (GTK_IM_MODULE=tawc, notes/text-input.md "X11 programs").
        me.phie.tawc.launcher.X11InputMethod.install(app, File(rootfs))
        me.phie.tawc.launcher.Gtk4Lists.install(app)
        me.phie.tawc.folders.FolderVolumes.install(app, distroId, File(rootfs))
        if (!Settings.sessionBus) return
        buses[distroId]?.let { b ->
            if (b.proc.isAlive) {
                b.lastUse = SystemClock.uptimeMillis()
                b.idleRounds = 0
                // Every GTK app on the bus quits when the daemon stops.
                if (b.server?.isOpen == true || connect(b, RECONNECT_TIMEOUT_MS) || programsRun(distroId)) return
            }
            stop(b)
        }
        backoff[distroId]?.let { (at, delay) ->
            if (SystemClock.uptimeMillis() - at < delay) return
        }
        try {
            writeGuestFiles(File(AppPaths.from(app).shareDir, "dbus"))
        } catch (t: Throwable) {
            Log.w(TAG, "dbus: writing guest files failed", t)
            return
        }
        LinuxAppearance.writeGtk3(File(rootfs), me.phie.tawc.ui.ThemeMode.isDark(app))
        LinuxAppearance.writeGtk4(File(rootfs))
        if (orphansStopped.add(distroId)) stopOrphans(distroId)
        // The next one to show up is the new daemon's.
        File(rootfs, SOCKET).delete()
        val proc = try {
            method.startInside(rootfs, ". $GUEST_DIR/$SCRIPT")
        } catch (t: Throwable) {
            Log.w(TAG, "dbus: starting the session bus failed", t)
            return
        }
        runCatching { proc.outputStream.close() }
        val bus = Bus(distroId, rootfs, proc, MethodRunHelper.pidOf(proc), System.currentTimeMillis())
        GuestServices.add(bus.pid)
        buses[distroId] = bus
        thread(name = "tawc-dbus-log", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { Log.i(TAG, "dbus: $it") }
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            executor.execute { onExited(bus, code) }
        }
        if (idleTask == null) {
            idleTask = executor.scheduleWithFixedDelay({ idleCheck() }, IDLE_CHECK_MS, IDLE_CHECK_MS, TimeUnit.MILLISECONDS)
        }
        if (!connect(bus, CONNECT_TIMEOUT_MS)) {
            // Dead: onExited deals with it. Alive but unreachable: give up
            // for a while, unless a program that didn't wait uses it.
            if (bus.proc.isAlive) {
                if (programsRun(distroId)) {
                    connectLater(bus)
                } else {
                    backoff[distroId] = SystemClock.uptimeMillis() to FAILED_RETRY_MS
                    stop(bus)
                }
            }
            return
        }
        backoff.remove(distroId)
    }

    /** True once the server owns its name on the bus. */
    private fun connect(bus: Bus, timeoutMs: Long): Boolean {
        val socket = File(bus.rootfs, SOCKET)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var polls = 0
        var last: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline && bus.proc.isAlive) {
            if (socket.exists()) {
                var conn: DBusConnection? = null
                try {
                    conn = open(socket.path)
                    conn.onError = { Log.w(TAG, "dbus: ${bus.distroId}: ${it.message}") }
                    val screenCast = ScreenCastPortal(conn, ScreenShares.forDistro(bus.distroId, bus.rootfs))
                    val shortcuts = GlobalShortcutsPortal(conn, GlobalShortcuts.keeper(app, bus.distroId))
                    val remote = RemoteDesktopPortal(conn, Typing(app, bus.distroId))
                    val location = LocationPortal(conn, PhoneLocation.locator(app, bus.distroId))
                    val portal = SettingsPortal(conn, screenCast, shortcuts, remote, location) { LinuxAppearance.portalValues(app) }
                    val ibus = IbusPortal(conn)
                    val screenSaver = ScreenSaver(conn) { NativeBridge.setKeepScreenOnPids(bus.distroId, it) }
                    val apks = me.phie.tawc.apk.ApkOpener(conn) { me.phie.tawc.apk.ApkOpener.ask(app, bus.distroId, bus.rootfs, it) }
                    val (folders, endFolders) = me.phie.tawc.folders.FolderVolumes.on(app, bus.distroId, conn)
                    val media = MediaPlayers(
                        conn, LinuxMedia.sinkFor(bus.distroId, bus.generation), SystemClock::elapsedRealtime,
                        me.phie.tawc.battery.AppPower::wake,
                    )
                    val server = NotificationServer(
                        conn, LinuxNotifications.sinkFor(bus.distroId, bus.generation), BuildConfig.VERSION_NAME,
                        { ibus.handle(it) || portal.handle(it) || screenSaver.handle(it) || apks.handle(it) || folders.handle(it) },
                        {
                            screenCast.senderGone(it)
                            shortcuts.senderGone(it)
                            remote.senderGone(it)
                            location.senderGone(it)
                            ibus.senderGone(it)
                            screenSaver.senderGone(it)
                        },
                        media::onSignal,
                    )
                    if (!server.register(ownName = Settings.linuxNotifications)) {
                        Log.w(TAG, "dbus: another notification service runs in ${bus.distroId}")
                    }
                    if (!portal.register()) Log.w(TAG, "dbus: another portal runs in ${bus.distroId}")
                    // Before the program starts: Qt looks for IBus once, at startup.
                    if (!ibus.register()) Log.w(TAG, "dbus: another IBus portal runs in ${bus.distroId}")
                    if (!screenSaver.register()) Log.w(TAG, "dbus: another screen saver runs in ${bus.distroId}")
                    if (!apks.register()) Log.w(TAG, "dbus: another Android Installer runs in ${bus.distroId}")
                    if (!folders.register()) Log.w(TAG, "dbus: another owner of the remote folders runs in ${bus.distroId}")
                    conn.onClosed = {
                        endFolders()
                        screenCast.closeAll()
                        shortcuts.closeAll()
                        remote.closeAll()
                        location.closeAll()
                        ibus.close()
                        media.close()
                        screenSaver.close()
                        executor.execute { onServerClosed(bus) }
                    }
                    // Dropped before onClosed was set.
                    if (!conn.isOpen) throw java.io.IOException("the bus closed the connection")
                    media.start()
                    bus.server = server
                    bus.portal = portal
                    bus.reconnectDelay.connected(SystemClock.uptimeMillis())
                    return true
                } catch (t: Throwable) {
                    conn?.close()
                    last = t
                }
            }
            Thread.sleep(if (++polls <= FAST_POLLS) FAST_POLL_MS else SLOW_POLL_MS)
        }
        if (bus.proc.isAlive) Log.w(TAG, "dbus: no connection to the session bus of ${bus.distroId}", last)
        return false
    }

    /**
     * tawcroot shows the app (same real uid) to guests as uid 0, so
     * dbus-daemon expects that; other methods see the real uid.
     */
    private fun open(path: String): DBusConnection {
        val s = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            s.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
        } catch (t: Throwable) {
            runCatching { s.close() }
            throw t
        }
        val close = {
            runCatching { s.shutdownInput() }
            runCatching { s.shutdownOutput() }
            runCatching { s.close() }
            Unit
        }
        // We only send descriptors; any that come in are closed, not kept.
        val input = object : java.io.FilterInputStream(s.inputStream) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { dropFds() }
            override fun read(): Int = super.read().also { dropFds() }
            private fun dropFds() {
                s.ancillaryFileDescriptors?.forEach { fd -> runCatching { Os.close(fd) } }
            }
        }
        return DBusConnection.open(
            input, s.outputStream, close,
            uids = listOf(0L, android.os.Process.myUid().toLong()),
            name = "tawc-dbus",
            attachFds = { fds -> s.setFileDescriptorsForSend(fds.takeIf { it.isNotEmpty() }?.toTypedArray()) },
        )
    }

    private fun onServerClosed(bus: Bus) {
        // Connected again already ([start]).
        if (bus.server?.isOpen == true) return
        bus.server = null
        bus.portal = null
        LinuxNotifications.busGone(bus.distroId, bus.generation)
        if (buses[bus.distroId] !== bus || !bus.proc.isAlive) return
        Log.w(TAG, "dbus: lost the session bus of ${bus.distroId}, connecting again")
        connectLater(bus)
    }

    /**
     * Connect again, for as long as the daemon runs: every GTK app on the
     * bus quits when it stops, so only [idleCheck] or an Exit stops it.
     */
    private fun connectLater(bus: Bus) {
        if (bus.reconnect != null) return
        bus.reconnect = executor.schedule({
            bus.reconnect = null
            if (buses[bus.distroId] === bus && bus.proc.isAlive && bus.server?.isOpen != true &&
                !connect(bus, RECONNECT_TIMEOUT_MS)
            ) {
                connectLater(bus)
            }
        }, bus.reconnectDelay.next(SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)
    }

    private fun onExited(bus: Bus, code: Int) {
        GuestServices.remove(bus.pid)
        if (code == EXIT_NOT_INSTALLED) {
            backoff[bus.distroId] = SystemClock.uptimeMillis() to MISSING_RETRY_MS
            Log.i(TAG, "dbus: no notifications for ${bus.distroId} until it has dbus-daemon")
        }
        if (buses[bus.distroId] === bus) buses.remove(bus.distroId)
        bus.server?.close()
    }

    private fun stop(bus: Bus) {
        if (buses[bus.distroId] === bus) buses.remove(bus.distroId)
        bus.server?.close()
        signal(bus, OsConstants.SIGTERM)
        if (!bus.proc.waitFor(2, TimeUnit.SECONDS)) {
            signal(bus, OsConstants.SIGKILL)
            bus.proc.waitFor(1, TimeUnit.SECONDS)
        }
        GuestServices.remove(bus.pid)
    }

    /** The script is a session leader, so its pid is the process group. */
    private fun signal(bus: Bus, sig: Int) {
        if (bus.pid > 0) {
            try {
                Os.kill(-bus.pid, sig)
                return
            } catch (_: ErrnoException) {
            }
        }
        if (sig == OsConstants.SIGKILL) bus.proc.destroyForcibly() else bus.proc.destroy()
    }

    /** Stop buses whose distro has had nothing else running for two checks. */
    private fun idleCheck() {
        if (buses.isEmpty()) {
            idleTask?.cancel(false)
            idleTask = null
            return
        }
        val busy = busy(buses.keys) ?: return
        for (bus in buses.values.toList()) {
            if (bus.distroId in busy || SystemClock.uptimeMillis() - bus.lastUse < MIN_AGE_MS) {
                bus.idleRounds = 0
                continue
            }
            if (++bus.idleRounds >= 2) {
                Log.i(TAG, "dbus: nothing runs in ${bus.distroId}, stopping its bus")
                stop(bus)
            }
        }
    }

    /** Which of [distroIds] run a program; null if that can't be told. */
    private fun busy(distroIds: Set<String>): Set<String>? = try {
        val store = InstallationStore(app)
        ProcessScanner.busyInstalls(app, distroIds.mapNotNull { store.load(it) })
    } catch (t: Throwable) {
        Log.w(TAG, "dbus: process scan failed", t)
        null
    }

    private fun programsRun(distroId: String): Boolean = busy(setOf(distroId))?.contains(distroId) != false

    /** A bus an earlier app process left behind holds the socket. */
    private fun stopOrphans(distroId: String) {
        try {
            val store = InstallationStore(app)
            val inst = store.load(distroId) ?: return
            val stale = ProcessScanner.scan(app, listOf(inst)).processes.filter {
                it.ownerInstallId == distroId && it.guestCommand.contains("$GUEST_DIR/")
            }
            for (p in stale) {
                Log.i(TAG, "dbus: stopping leftover ${p.displayCommand} (pid ${p.pid})")
                ProcessScanner.stop(p)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "dbus: leftover scan failed", t)
        }
    }

    private fun writeGuestFiles(dir: File) {
        copyAsset("dbus/$SCRIPT", File(dir, SCRIPT))
        copyAsset("dbus/session.conf", File(dir, "session.conf"))
        // Services that must not start on demand (session.conf).
        val services = File(dir, "services")
        val names = me.phie.tawc.AssetLists.of(app, "dbus/services").toSet()
        services.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
        for (name in names) copyAsset("dbus/services/$name", File(services, name))
    }

    private fun copyAsset(name: String, dest: File) {
        val bytes = app.assets.open(name).use { it.readBytes() }
        if (dest.isFile && dest.readBytes().contentEquals(bytes)) return
        dest.parentFile?.mkdirs()
        dest.writeBytes(bytes)
    }

    /** `<appData>/distros/<id>/rootfs` -> id. */
    private fun distroOfRootfs(rootfs: String): String? {
        val parts = rootfs.trimEnd('/').split('/')
        val n = parts.size
        return if (n >= 3 && parts[n - 1] == "rootfs" && parts[n - 3] == "distros") parts[n - 2] else null
    }
}
