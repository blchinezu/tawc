package me.phie.tawc.syncthing

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Syncthing in a distro (notes/syncthing.md): started only by a tap on
 * its tile, one per distro, each on its own ports, kept alive by
 * [SyncthingService] with a notification of its own. Its processes are
 * [GuestServices], so TAWC's session notification and the distro lock
 * never count them as programs.
 *
 * Blocking calls ([ensureRunning], [stop]) run off the main thread; each
 * distro has its own lock, so one distro's slow start doesn't hold
 * another's stop.
 */
object Syncthing {
    private const val TAG = "tawc"

    /** Syncthing's home in the guest: config, keys, database. */
    const val GUEST_HOME = "/root/.local/state/syncthing"
    private const val BINARY = "usr/bin/syncthing"
    private const val GUI_USER = "tawc"
    private const val GUI_FIRST_PORT = 8384
    private const val READY_TIMEOUT_MS = 60_000L
    private const val SETUP_TIMEOUT_MS = 120_000L

    /** What a Stop allows Syncthing for its own shutdown. */
    const val POLITE_STOP_MS = 10_000L

    /** The same, when a teardown (Exit, uninstall) waits on it. */
    const val TEARDOWN_STOP_MS = 3_000L

    /** Session length for a locked distro: ends after this long unused. */
    const val LOCKED_SESSION_S = 600L
    private const val LOG_LINES = 60
    private const val ADOPTED_POLL_MS = 10_000L

    /** A running Syncthing, as the notification shows it. */
    data class Running(val installId: String, val label: String)

    class StartException(message: String, val log: String = "") : Exception(message)

    /** [proc] is null for one TAWC found running and took over. */
    private class Run(val installId: String, val label: String, val pid: Int, val proc: Process?) {
        val log = ArrayDeque<String>()
        fun alive(): Boolean = proc?.isAlive ?: File("/proc/$pid").exists()
        fun logTail(): String = synchronized(log) { log.joinToString("\n") }
        fun addLog(line: String) = synchronized(log) {
            log.addLast(line)
            while (log.size > LOG_LINES) log.removeFirst()
        }
    }

    private enum class Probe { OURS, OTHER, NONE }

    private lateinit var app: Context

    /** Guards [runs] and [service], so a start racing the service's stop either keeps it or starts a new one. */
    private val lock = Any()
    private val runs = LinkedHashMap<String, Run>()
    private var service: Any? = null
    private val distroLocks = ConcurrentHashMap<String, Any>()
    private val _running = MutableStateFlow<List<Running>>(emptyList())

    /** Every running Syncthing, in start order. */
    val running: StateFlow<List<Running>> = _running.asStateFlow()

    /** Starts [SyncthingService]; set by [SyncthingService.install]. */
    @Volatile
    var starter: (() -> Unit)? = null

    @Volatile
    private var adopted = false

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun isInstalled(rootfs: File): Boolean =
        Files.exists(File(rootfs, BINARY).toPath(), LinkOption.NOFOLLOW_LINKS)

    fun isRunning(installId: String): Boolean = synchronized(lock) { installId in runs }

    fun runningIds(): Set<String> = synchronized(lock) { runs.keys.toSet() }

    private fun configFile(rootfs: File) = File(rootfs, GUEST_HOME.removePrefix("/") + "/config.xml")

    private fun lockFor(id: String): Any = distroLocks.getOrPut(id) { Any() }

    private fun label(inst: Installation) = DistroRegistry.displayLabel(inst)

    /**
     * Start Syncthing in [inst] unless it runs, and wait until its GUI
     * answers. Returns how to reach the GUI. Blocking.
     */
    internal fun ensureRunning(inst: Installation): SyncthingConfig.Gui {
        synchronized(lockFor(inst.id)) {
            return ensureLocked(inst)
        }
    }

    private fun ensureLocked(inst: Installation): SyncthingConfig.Gui {
        val rootfs = InstallationStore(app).rootfsDir(inst.id)
        if (!isInstalled(rootfs)) throw StartException(app.getString(R.string.syncthing_not_installed, label(inst)))
        val cfg = configFile(rootfs)
        synchronized(lock) { runs[inst.id] }?.let { run ->
            if (run.alive()) {
                val gui = readGui(cfg)
                waitReady(gui, run)
                return gui
            }
        }
        // Not known to this process, but one may run: left by an earlier
        // TAWC process, or started in a terminal.
        readGuiOrNull(cfg)?.let { gui ->
            if (probe(gui) == Probe.OURS) {
                adopt(inst)
                return gui
            }
        }
        val method = InstallationMethod.forKey(app, inst.method)
        if (method !is TawcrootMethod) throw StartException(app.getString(R.string.syncthing_tawcroot_only))
        if (!cfg.exists()) setup(inst, method, rootfs, cfg)
        applyLockSession(inst, cfg)
        val gui = readGui(cfg)
        when (probe(gui)) {
            Probe.OURS -> {
                adopt(inst)
                return gui
            }
            Probe.OTHER -> throw StartException(app.getString(R.string.syncthing_port_taken, gui.hostHeader))
            Probe.NONE -> Unit
        }
        val run = start(inst, method, rootfs)
        waitReady(gui, run)
        return gui
    }

    /** A one-time login token from [gui] (Syncthing 2.2+), or null (no password set, older Syncthing). */
    internal fun loginToken(gui: SyncthingConfig.Gui): String? {
        val key = gui.apiKey ?: return null
        val r = runCatching { LoopbackHttp.request(gui, "POST", "/rest/auth/logintoken", key) }.getOrNull() ?: return null
        if (r.status != 200) return null
        return TOKEN_FIELD.find(r.body)?.groupValues?.get(1)
    }

    private val TOKEN_FIELD = Regex("\"token\"\\s*:\\s*\"([^\"]+)\"")

    private fun readGuiOrNull(cfg: File): SyncthingConfig.Gui? =
        runCatching { SyncthingConfig.readGui(cfg.readText()) }.getOrNull()

    private fun readGui(cfg: File): SyncthingConfig.Gui =
        readGuiOrNull(cfg) ?: throw StartException(app.getString(R.string.syncthing_bad_config))

    /**
     * Whose GUI answers at [gui]: ours when it takes this config's API
     * key. One without a key, or with TLS (no TLS here), counts as ours
     * when it answers at all.
     */
    private fun probe(gui: SyncthingConfig.Gui): Probe = try {
        if (gui.tls) {
            java.net.Socket().use { it.connect(InetSocketAddress(gui.host, gui.port), 1000) }
            Probe.OURS
        } else {
            val key = gui.apiKey
            val r = if (key == null) {
                LoopbackHttp.request(gui, "GET", "/rest/noauth/health")
            } else {
                LoopbackHttp.request(gui, "GET", "/rest/system/ping", key)
            }
            if (r.status == 200) Probe.OURS else Probe.OTHER
        }
    } catch (_: IOException) {
        Probe.NONE
    }

    private fun waitReady(gui: SyncthingConfig.Gui, run: Run) {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (true) {
            if (probe(gui) == Probe.OURS) return
            if (!run.alive()) {
                throw StartException(app.getString(R.string.syncthing_exited, run.proc?.let { exitCode(it) } ?: -1), run.logTail())
            }
            if (System.currentTimeMillis() > deadline) {
                throw StartException(app.getString(R.string.syncthing_timeout, (READY_TIMEOUT_MS / 1000).toInt()), run.logTail())
            }
            Thread.sleep(300)
        }
    }

    private fun exitCode(p: Process): Int = runCatching { p.exitValue() }.getOrDefault(-1)

    /**
     * First start in a distro: keys and a config with a random GUI
     * password nobody needs (the tile logs in with the API key), then
     * this distro's own ports.
     */
    private fun setup(inst: Installation, method: InstallationMethod, rootfs: File, cfg: File) {
        val guiPort = pickPort(GUI_FIRST_PORT, inst.id, ::guiPortFree)
        val syncPort = pickPort(SyncthingConfig.DEFAULT_SYNC_PORT, inst.id, ::syncPortFree)
        Log.i(TAG, "syncthing: setting up ${inst.id} (gui $guiPort, sync $syncPort)")
        val proc = try {
            method.startInside(
                rootfs.absolutePath,
                "exec syncthing generate --home=$GUEST_HOME --gui-user=$GUI_USER --gui-password=- --no-port-probing 2>&1",
            )
        } catch (e: Exception) {
            throw StartException(app.getString(R.string.syncthing_setup_failed), e.message.orEmpty())
        }
        runCatching { proc.outputStream.use { it.write(randomSecret().toByteArray()) } }
        val out = StringBuilder()
        val reader = thread(name = "tawc-syncthing-setup", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { if (out.length < 16_384) out.appendLine(it) }
            }
        }
        val done = proc.waitFor(SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!done) proc.destroyForcibly()
        reader.join(2000)
        if (!done || proc.exitValue() != 0 || !cfg.exists()) {
            throw StartException(app.getString(R.string.syncthing_setup_failed), out.toString().trim())
        }
        var xml = cfg.readText()
        xml = SyncthingConfig.withGuiAddress(xml, "127.0.0.1:$guiPort")
        xml = SyncthingConfig.withSyncPort(xml, syncPort)
        xml = SyncthingConfig.withStartBrowser(xml, false)
        writeConfig(cfg, xml)
    }

    /** A port no other distro's Syncthing uses and nothing listens on now. */
    private fun pickPort(first: Int, installId: String, isFree: (Int) -> Boolean): Int {
        val store = InstallationStore(app)
        val taken = store.list().filter { it.id != installId }.flatMapTo(HashSet()) { other ->
            runCatching { SyncthingConfig.usedPorts(configFile(store.rootfsDir(other.id)).readText()) }
                .getOrDefault(emptySet())
        }
        return SyncthingConfig.pickPort(first, taken, isFree = isFree)
            ?: throw StartException(app.getString(R.string.syncthing_no_port))
    }

    private fun guiPortFree(port: Int): Boolean = runCatching {
        ServerSocket().use { it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) }
    }.isSuccess

    private fun syncPortFree(port: Int): Boolean = runCatching {
        ServerSocket().use { it.bind(InetSocketAddress(port)) }
        DatagramSocket(port).close()
    }.isSuccess

    /**
     * A locked distro's GUI session ends after [LOCKED_SESSION_S] unused,
     * so a browser left logged in doesn't outlast the lock for long. Back
     * to the default once it isn't locked (only if TAWC set the short one).
     */
    private fun applyLockSession(inst: Installation, cfg: File) {
        val xml = runCatching { cfg.readText() }.getOrNull() ?: return
        val current = SyncthingConfig.sessionSeconds(xml) ?: return
        val want = when {
            DistroLock.guards(app, inst) -> LOCKED_SESSION_S
            current == LOCKED_SESSION_S -> SyncthingConfig.DEFAULT_SESSION_S
            else -> current
        }
        if (want != current) writeConfig(cfg, SyncthingConfig.withSessionSeconds(xml, want))
    }

    /** Whole-file replace, owner-only like Syncthing's own. */
    private fun writeConfig(cfg: File, xml: String) {
        val tmp = File(cfg.parentFile, ".config.xml.tawc")
        tmp.writeText(xml)
        runCatching { Os.chmod(tmp.absolutePath, "600".toInt(8)) }
        if (!tmp.renameTo(cfg)) {
            tmp.delete()
            throw StartException(app.getString(R.string.syncthing_bad_config))
        }
    }

    private fun randomSecret(): String {
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * The thread that spawns Syncthing stays with it until it ends:
     * tawcroot has the kernel SIGKILL it when its parent dies, and for
     * the kernel that is the thread, not the app. A pooled one (this
     * runs on Dispatchers.IO) retires once idle and would take it along.
     */
    private fun start(inst: Installation, method: InstallationMethod, rootfs: File): Run {
        val started = CompletableFuture<Run>()
        thread(name = "tawc-syncthing-run", isDaemon = true) {
            val proc = try {
                method.startInside(rootfs.absolutePath, "exec syncthing serve --home=$GUEST_HOME --no-browser --no-upgrade 2>&1")
            } catch (e: Exception) {
                started.completeExceptionally(e)
                return@thread
            }
            runCatching { proc.outputStream.close() }
            val run = Run(inst.id, label(inst), MethodRunHelper.pidOf(proc), proc)
            GuestServices.add(run.pid)
            register(run)
            Log.i(TAG, "syncthing: started in ${inst.id}")
            started.complete(run)
            runCatching { proc.inputStream.bufferedReader().forEachLine(run::addLog) }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            onExited(run, code)
        }
        return try {
            started.get()
        } catch (e: ExecutionException) {
            throw StartException(app.getString(R.string.syncthing_start_failed), e.cause?.message.orEmpty())
        }
    }

    /** Take over a Syncthing TAWC didn't start (or an earlier TAWC process did). */
    private fun adopt(inst: Installation) {
        if (isRunning(inst.id)) return
        val procs = runCatching { ProcessScanner.scan(app, listOf(inst)).processes }.getOrDefault(emptyList())
            .filter { it.ownerInstallId == inst.id && it.displayCommand == "syncthing" }
        val pids = procs.map { it.pid }.toSet()
        val root = procs.firstOrNull { it.parentPid !in pids } ?: return
        val run = Run(inst.id, label(inst), root.pid, null)
        GuestServices.add(run.pid)
        register(run)
        Log.i(TAG, "syncthing: took over the one running in ${inst.id}")
        pollAdopted()
    }

    /**
     * Once per process, when a TAWC screen first opens: take over every
     * Syncthing still running, so its notification and Stop come back.
     * Never starts one.
     */
    fun adoptRunningOnce() {
        if (!::app.isInitialized || adopted) return
        adopted = true
        thread(name = "tawc-syncthing-adopt", isDaemon = true) {
            try {
                val store = InstallationStore(app)
                for (inst in store.list()) {
                    if (inst.state != Installation.State.READY || inst.method != TawcrootMethod.KEY) continue
                    val rootfs = store.rootfsDir(inst.id)
                    if (!isInstalled(rootfs)) continue
                    val gui = readGuiOrNull(configFile(rootfs)) ?: continue
                    synchronized(lockFor(inst.id)) {
                        if (!isRunning(inst.id) && probe(gui) == Probe.OURS) adopt(inst)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "syncthing: looking for running ones failed", t)
            }
        }
    }

    @Volatile
    private var polling = false

    /** Adopted runs have no Process to wait on: look for their pid now and then. */
    private fun pollAdopted() {
        synchronized(lock) {
            if (polling) return
            polling = true
        }
        thread(name = "tawc-syncthing-poll", isDaemon = true) {
            while (true) {
                Thread.sleep(ADOPTED_POLL_MS)
                val adoptedRuns = synchronized(lock) {
                    val list = runs.values.filter { it.proc == null }
                    if (list.isEmpty()) polling = false
                    list
                }
                if (adoptedRuns.isEmpty()) return@thread
                for (r in adoptedRuns) if (!r.alive()) onExited(r, -1)
            }
        }
    }

    private fun register(run: Run) {
        val start = synchronized(lock) {
            runs[run.installId] = run
            publish()
            service == null
        }
        // Exit's later kill passes leave a Syncthing started after it alone.
        SessionHolds.noteStart()
        if (start) starter?.invoke()
    }

    private fun onExited(run: Run, code: Int) {
        GuestServices.remove(run.pid)
        val removed = synchronized(lock) {
            (runs[run.installId] === run).also {
                if (it) {
                    runs.remove(run.installId)
                    publish()
                }
            }
        }
        if (removed) Log.i(TAG, "syncthing: ${run.installId} stopped ($code)")
    }

    private fun publish() {
        _running.value = runs.values.map { Running(it.installId, it.label) }
    }

    /**
     * Stop [installId]'s Syncthing: its own shutdown first (what the
     * page's Shutdown does), then SIGTERM, then SIGKILL for everything in
     * its session. Blocking, up to [politeMs] plus a few seconds.
     */
    fun stop(installId: String, politeMs: Long = POLITE_STOP_MS) {
        synchronized(lockFor(installId)) { stopLocked(installId, politeMs) }
    }

    private fun stopLocked(installId: String, politeMs: Long) {
        val run = synchronized(lock) { runs[installId] } ?: return
        val gui = readGuiOrNull(configFile(InstallationStore(app).rootfsDir(installId)))
        val key = gui?.apiKey
        if (gui != null && key != null && !gui.tls) {
            runCatching { LoopbackHttp.request(gui, "POST", "/rest/system/shutdown", key) }
        }
        if (!waitGone(run, politeMs)) {
            signal(run.pid, OsConstants.SIGTERM)
            if (!waitGone(run, 2_000)) {
                val sid = sessionOf(run.pid) ?: run.pid
                for (pid in sessionPids(sid)) signal(pid, OsConstants.SIGKILL)
                waitGone(run, 1_000)
            }
        }
        if (!run.alive()) onExited(run, run.proc?.let { exitCode(it) } ?: 0)
    }

    /** [stop] for every running one, in parallel. Blocking. */
    fun stopAll(politeMs: Long = POLITE_STOP_MS) {
        runningIds().map { id -> thread(name = "tawc-syncthing-stop", isDaemon = true) { stop(id, politeMs) } }
            .forEach { it.join() }
    }

    /** [stopAll] off the calling thread. */
    fun stopAllAsync() {
        thread(name = "tawc-syncthing-stop-all", isDaemon = true) { stopAll() }
    }

    /**
     * Before a teardown kills everything in [installId]'s rootfs (Exit,
     * uninstall, export): a short chance to shut down cleanly.
     */
    fun stopForTeardown(installId: String) {
        if (::app.isInitialized && isRunning(installId)) stop(installId, TEARDOWN_STOP_MS)
    }

    private fun waitGone(run: Run, ms: Long): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (run.alive()) {
            if (System.currentTimeMillis() > deadline) return false
            Thread.sleep(100)
        }
        return true
    }

    private fun signal(pid: Int, sig: Int) {
        if (pid <= 0) return
        try {
            Os.kill(pid, sig)
        } catch (_: ErrnoException) {
        }
    }

    /** Syncthing's worker runs in a process group of its own, so a group kill misses it: kill by session. */
    private fun sessionOf(pid: Int): Int? = runCatching { statField(File("/proc/$pid/stat").readText(), 3) }.getOrNull()

    private fun sessionPids(sid: Int): List<Int> =
        (File("/proc").listFiles() ?: emptyArray()).mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            pid.takeIf { runCatching { statField(File(dir, "stat").readText(), 3) == sid }.getOrDefault(false) }
        }

    /** Field [index] after the command name in /proc/<pid>/stat (0: state, 1: ppid, 2: pgrp, 3: session). */
    private fun statField(stat: String, index: Int): Int =
        stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')[index].toInt()

    // Service side, mirroring SessionHolds: start and stop serialise on [lock].

    internal fun serviceStarted(token: Any) = synchronized(lock) { service = token }

    /** If nothing runs, mark the service dead and return true: the caller must then stop. */
    internal fun serviceStopIfIdle(token: Any): Boolean = synchronized(lock) {
        if (runs.isNotEmpty()) return false
        if (service === token) service = null
        true
    }

    internal fun serviceStopped(token: Any) = synchronized(lock) {
        if (service === token) service = null
    }
}
