package me.phie.tawc.audio

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.Settings
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The rootfs half of the audio bridge (notes/audio.md): PipeWire,
 * WirePlumber and pipewire-pulse, run by the `tawc-audio.sh`
 * asset inside the distro, talking to [AudioBridge] through a socket in
 * the shared `/usr/share/tawc/audio/`.
 *
 * Lifetime follows [SessionHolds]: [ensure] starts the stack when a
 * user command or terminal starts in a distro, and [stopIfIdle] (from
 * [me.phie.tawc.session.SessionService], once the last hold is gone)
 * stops it before the stray scan would count it. The stack takes no
 * hold of its own, so it never keeps the session alive by itself. A
 * stack that ends by itself is started again.
 *
 * One stack at a time: the socket is shared by every distro, so a
 * second distro gets no audio while the first one's stack runs.
 * Everything runs on one executor thread, so a stop always finishes
 * before the next start.
 */
internal object AudioStack {
    private const val TAG = "tawc"
    private const val GUEST_DIR = "/usr/share/tawc/audio"
    private const val SCRIPT = "tawc-audio.sh"
    /** Our PipeWire module, for the ABIs it is built for. */
    private const val HELPER = "tawc-audio"
    /** tawc-audio.sh's exit status when PipeWire isn't installed. */
    private const val EXIT_NOT_INSTALLED = 3
    /** And when [HELPER] doesn't work with this distro's PipeWire. */
    private const val EXIT_NO_HELPER = 4
    private const val MISSING_RETRY_MS = 30_000L
    private const val RESTART_DELAY_MS = 2_000L
    private const val RESTARTS = 5
    private const val RESTARTS_WITHIN_MS = 300_000L
    private val STACK_COMMANDS = setOf("pipewire", "wireplumber", "pipewire-pulse", HELPER)

    private class Running(
        val method: InstallationMethod,
        val rootfs: String,
        val fifo: Boolean,
        val proc: java.lang.Process,
        val pid: Int,
    )

    private lateinit var app: Context
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tawc-audio-stack").apply { isDaemon = true }
    }

    // Executor thread only.
    private var running: Running? = null
    private val notInstalledAt = HashMap<String, Long>()
    /** Rootfses already searched for a stack of an earlier app process. */
    private val orphansChecked = HashSet<String>()
    /** When stacks that ended by themselves were started again. */
    private val restarts = ArrayDeque<Long>()

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** A user command or terminal is starting in [rootfs]. Async. */
    fun ensure(method: InstallationMethod, rootfs: String) {
        if (!::app.isInitialized || !Settings.audioEnabled) return
        executor.execute { startIfNeeded(method, rootfs) }
    }

    /** [ensure] for an install id (terminal tabs know only that). */
    fun ensureForInstall(id: String) {
        if (!::app.isInitialized || !Settings.audioEnabled) return
        executor.execute { startIn(id) }
    }

    private fun startIn(id: String) {
        val store = InstallationStore(app)
        val inst = store.load(id) ?: return
        val method = InstallationMethod.forKey(app, inst.method) ?: return
        startIfNeeded(method, store.rootfsDir(id).absolutePath)
    }

    /** Nothing runs in [id] any more, but in [next]: if the stack is in
     *  [id], it moves. Async. */
    fun move(id: String, next: String) {
        if (!::app.isInitialized) return
        executor.execute {
            if (running?.rootfs != InstallationStore(app).rootfsDir(id).absolutePath) return@execute
            stopNow()
            startIn(next)
        }
    }

    /** Stop the stack if nothing holds the session. Blocks up to a few seconds. */
    fun stopIfIdle() {
        if (!::app.isInitialized) return
        runCatching {
            executor.submit { if (SessionHolds.reasons.value.isEmpty()) stopNow() }.get(10, TimeUnit.SECONDS)
        }.onFailure { Log.w(TAG, "audio: stop failed", it) }
    }

    /** Stop the stack regardless of holds (Exit, audio turned off). Async. */
    fun stopAll() {
        if (!::app.isInitialized) return
        executor.execute { stopNow() }
    }

    /**
     * Stop the stack if it runs in [rootfs], and don't start it again there.
     * Whether it did. Blocks up to a few seconds.
     */
    fun stopFor(rootfs: String): Boolean {
        if (!::app.isInitialized) return false
        return runCatching {
            executor.submit<Boolean> {
                (running?.rootfs == rootfs).also { if (it) stopNow() }
            }.get(10, TimeUnit.SECONDS)
        }.onFailure { Log.w(TAG, "audio: stop failed", it) }.getOrDefault(false)
    }

    private fun startIfNeeded(method: InstallationMethod, rootfs: String, fifo: Boolean = false) {
        if (!Settings.audioEnabled) return
        // Started after every hold went away: nothing would stop it.
        if (SessionHolds.reasons.value.isEmpty()) return
        running?.let {
            if (it.proc.isAlive) return
            // Its daemons outlive a script that was killed.
            signal(it, OsConstants.SIGKILL)
            AudioBridge.stop()
            running = null
        }
        notInstalledAt[rootfs]?.let {
            if (SystemClock.uptimeMillis() - it < MISSING_RETRY_MS) return
        }
        val dir = File(AppPaths.from(app).shareDir, "audio")
        val haveHelper = try {
            writeGuestFiles(dir)
        } catch (t: Throwable) {
            Log.w(TAG, "audio: writing $dir failed", t)
            return
        }
        stopOrphans(rootfs)
        val useFifo = fifo || !haveHelper || !AudioBridge.start(app, dir, fifo = false)
        if (useFifo) AudioBridge.start(app, dir, fifo = true)
        val proc = try {
            method.startInside(rootfs, "exec /bin/sh $GUEST_DIR/$SCRIPT" + if (useFifo) " fifo" else "")
        } catch (t: Throwable) {
            Log.w(TAG, "audio: starting PipeWire failed", t)
            AudioBridge.stop()
            return
        }
        runCatching { proc.outputStream.close() }
        val r = Running(method, rootfs, useFifo, proc, MethodRunHelper.pidOf(proc))
        GuestServices.add(r.pid)
        running = r
        thread(name = "tawc-audio-log", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { Log.i(TAG, "audio: $it") }
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            executor.execute { onExited(r, code) }
        }
    }

    private fun onExited(r: Running, code: Int) {
        GuestServices.remove(r.pid)
        if (code == EXIT_NOT_INSTALLED) {
            notInstalledAt[r.rootfs] = SystemClock.uptimeMillis()
            Log.i(TAG, "audio: no sound for this distro until it has pipewire-pulse and wireplumber")
        } else {
            Log.i(TAG, "audio: stack exited ($code)")
        }
        if (running !== r) return
        // The script ends its daemons itself, unless it was killed.
        if (code > 128) signal(r, OsConstants.SIGKILL)
        running = null
        AudioBridge.stop()
        when {
            code == EXIT_NOT_INSTALLED -> {}
            code == EXIT_NO_HELPER && !r.fifo -> {
                Log.i(TAG, "audio: taking the older route for this distro")
                startIfNeeded(r.method, r.rootfs, fifo = true)
            }
            mayRestart() -> executor.schedule(
                { startIfNeeded(r.method, r.rootfs, r.fifo) }, RESTART_DELAY_MS, TimeUnit.MILLISECONDS,
            )
            else -> Log.w(TAG, "audio: giving up until the next program starts")
        }
    }

    private fun mayRestart(): Boolean {
        val now = SystemClock.uptimeMillis()
        while (restarts.isNotEmpty() && now - restarts.first() > RESTARTS_WITHIN_MS) restarts.removeFirst()
        if (restarts.size >= RESTARTS) return false
        restarts.addLast(now)
        return true
    }

    private fun stopNow() {
        val r = running ?: return
        running = null
        signal(r, OsConstants.SIGTERM)
        if (!r.proc.waitFor(2, TimeUnit.SECONDS)) {
            signal(r, OsConstants.SIGKILL)
            r.proc.waitFor(1, TimeUnit.SECONDS)
        }
        AudioBridge.stop()
        GuestServices.remove(r.pid)
        Log.i(TAG, "audio: stack stopped")
    }

    /** The script is a session leader (tawcroot -s), so its pid is the
     *  process group of everything it started. */
    private fun signal(r: Running, sig: Int) {
        if (r.pid > 0) {
            try {
                Os.kill(-r.pid, sig)
                return
            } catch (_: ErrnoException) {
            }
        }
        if (sig == OsConstants.SIGKILL) r.proc.destroyForcibly() else r.proc.destroy()
    }

    /**
     * A stack the previous app process left behind (guests can outlive
     * it) holds the sockets and FIFOs; stop it before starting ours. Only
     * an earlier app process can have left one, and the scan is slow with
     * a browser open, so once per rootfs is enough.
     */
    private fun stopOrphans(rootfs: String) {
        if (rootfs in orphansChecked) return
        try {
            val store = InstallationStore(app)
            val inst = store.list().firstOrNull { store.rootfsDir(it.id).absolutePath == rootfs } ?: return
            val scan = ProcessScanner.scan(app, listOf(inst))
            orphansChecked += rootfs
            val stale = scan.processes.filter {
                it.displayCommand in STACK_COMMANDS || it.guestCommand.contains("$GUEST_DIR/$SCRIPT")
            }
            for (p in stale) {
                Log.i(TAG, "audio: stopping leftover ${p.displayCommand} (pid ${p.pid})")
                ProcessScanner.stop(p)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio: leftover scan failed", t)
        }
    }

    /** The guest files ride in the APK's assets/audio/. False: no [HELPER] for this ABI. */
    private fun writeGuestFiles(dir: File): Boolean {
        copyAsset("audio/$SCRIPT", File(dir, SCRIPT))
        for ((config, name) in listOf("config" to "pipewire.conf", "config-fifo" to "pipewire-fifo.conf")) {
            copyAsset("audio/$name", File(dir, "$config/pipewire/pipewire.conf.d/50-tawc.conf"))
            copyAsset("audio/wireplumber.conf", File(dir, "$config/wireplumber/wireplumber.conf.d/50-tawc.conf"))
        }
        val abi = Build.SUPPORTED_ABIS.first()
        if (HELPER !in me.phie.tawc.AssetLists.of(app, "audio/$abi")) return false
        copyAsset("audio/$abi/$HELPER", File(dir, "module/$HELPER.so"), executable = true)
        return true
    }

    /** Replaces, never overwrites: a leftover may still run the old one. */
    private fun copyAsset(name: String, dest: File, executable: Boolean = false) {
        val bytes = app.assets.open(name).use { it.readBytes() }
        if (dest.isFile && (!executable || dest.canExecute()) && dest.readBytes().contentEquals(bytes)) return
        dest.parentFile?.mkdirs()
        val fresh = File(dest.path + ".new")
        fresh.writeBytes(bytes)
        if (executable) fresh.setExecutable(true, false)
        if (!fresh.renameTo(dest)) throw IOException("cannot write $dest")
    }
}
