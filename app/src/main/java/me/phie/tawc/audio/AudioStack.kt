package me.phie.tawc.audio

import android.content.Context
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The rootfs half of the audio bridge (notes/audio.md): PipeWire,
 * WirePlumber and pipewire-pulse, run by the `tawc-audio.sh` asset
 * inside the distro, talking to [AudioBridge] through FIFOs in the
 * shared `/usr/share/tawc/audio/`.
 *
 * Lifetime follows [SessionHolds]: [ensure] starts the stack when a
 * user command or terminal starts in a distro, and [stopIfIdle] (from
 * [me.phie.tawc.session.SessionService], once the last hold is gone)
 * stops it before the stray scan would count it. The stack takes no
 * hold of its own, so it never keeps the session alive by itself.
 *
 * One stack at a time: the FIFOs are shared by every distro, so a
 * second distro gets no audio while the first one's stack runs.
 * Everything runs on one executor thread, so a stop always finishes
 * before the next start.
 */
internal object AudioStack {
    private const val TAG = "tawc"
    private const val GUEST_DIR = "/usr/share/tawc/audio"
    private const val SCRIPT = "tawc-audio.sh"
    /** tawc-audio.sh's exit status when PipeWire isn't installed. */
    private const val EXIT_NOT_INSTALLED = 3
    private const val MISSING_RETRY_MS = 30_000L
    private val STACK_COMMANDS = setOf("pipewire", "wireplumber", "pipewire-pulse")

    private class Running(val rootfs: String, val proc: java.lang.Process, val pid: Int)

    private lateinit var app: Context
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tawc-audio-stack").apply { isDaemon = true }
    }

    // Executor thread only.
    private var running: Running? = null
    private val notInstalledAt = HashMap<String, Long>()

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
        executor.execute {
            val store = InstallationStore(app)
            val inst = store.load(id) ?: return@execute
            val method = InstallationMethod.forKey(app, inst.method) ?: return@execute
            startIfNeeded(method, store.rootfsDir(id).absolutePath)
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

    private fun startIfNeeded(method: InstallationMethod, rootfs: String) {
        if (!Settings.audioEnabled) return
        // Started after every hold went away: nothing would stop it.
        if (SessionHolds.reasons.value.isEmpty()) return
        running?.let {
            if (it.proc.isAlive) return
            running = null
        }
        notInstalledAt[rootfs]?.let {
            if (SystemClock.uptimeMillis() - it < MISSING_RETRY_MS) return
        }
        val dir = File(AppPaths.from(app).shareDir, "audio")
        try {
            writeGuestFiles(dir)
        } catch (t: Throwable) {
            Log.w(TAG, "audio: writing $dir failed", t)
            return
        }
        stopOrphans(rootfs)
        AudioBridge.start(app, dir)
        val proc = try {
            method.startInside(rootfs, "exec /bin/sh $GUEST_DIR/$SCRIPT")
        } catch (t: Throwable) {
            Log.w(TAG, "audio: starting PipeWire failed", t)
            AudioBridge.stop()
            return
        }
        runCatching { proc.outputStream.close() }
        val r = Running(rootfs, proc, MethodRunHelper.pidOf(proc))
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
        if (running === r) {
            running = null
            AudioBridge.stop()
        }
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
     * it) holds the sockets and FIFOs; stop it before starting ours.
     */
    private fun stopOrphans(rootfs: String) {
        try {
            val store = InstallationStore(app)
            val inst = store.list().firstOrNull { store.rootfsDir(it.id).absolutePath == rootfs } ?: return
            val stale = ProcessScanner.scan(app, listOf(inst)).processes.filter {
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

    /** The guest script and configs ride in the APK's assets/audio/. */
    private fun writeGuestFiles(dir: File) {
        copyAsset("audio/$SCRIPT", File(dir, SCRIPT))
        copyAsset("audio/pipewire.conf", File(dir, "config/pipewire/pipewire.conf.d/50-tawc.conf"))
        copyAsset("audio/wireplumber.conf", File(dir, "config/wireplumber/wireplumber.conf.d/50-tawc.conf"))
    }

    private fun copyAsset(name: String, dest: File) {
        val bytes = app.assets.open(name).use { it.readBytes() }
        if (dest.isFile && dest.readBytes().contentEquals(bytes)) return
        dest.parentFile?.mkdirs()
        dest.writeBytes(bytes)
    }
}
