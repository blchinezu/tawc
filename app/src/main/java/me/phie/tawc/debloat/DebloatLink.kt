package me.phie.tawc.debloat

import android.content.Context
import android.os.Process
import android.system.OsConstants
import android.util.Log
import androidx.annotation.StringRes
import me.phie.tawc.R
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcSession
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The debloater's connection to Android (notes/debloater.md): the distro's
 * `adb` over Android's Wireless debugging, to this device itself, with
 * [ShellHelper] at the other end. Made when something is to be changed,
 * closed when its screen is left; wireless debugging goes off with it if
 * TAWC switched it on. Apps are installed over it too (notes/apk-install.md).
 *
 * All calls block; one at a time.
 */
object DebloatLink {
    private const val TAG = "tawc"
    private const val SCRIPT = "${AppCatalog.GUEST_DIR}/android-debloater/link.sh"

    /** link.sh's home in the guest; adb keeps its key under `.android`. */
    private const val KEY = "root/.local/state/tawc-debloater/.android/adbkey"
    private const val PREFS = "debloater"
    private const val PAIRED = "paired"
    private const val SWITCHED_ON = "switched_on"
    private const val KEEPS_PAIRINGS = "keeps_pairings"

    /** What Android's check of installs was, while TAWC has it off. */
    private const val CHECK_WAS = "check_was"
    private const val CHECK = "verifier_verify_adb_installs"

    private const val HELLO_MS = 25_000L
    private const val PAIR_MS = 30_000L
    private const val ANSWER_MS = 120_000L

    /** Android compiles large apps as it installs them. */
    private const val INSTALL_MS = 900_000L

    /** Android doesn't know this distro's key: pair (again). */
    class PairingNeeded : Exception()

    /** Wireless debugging is off and TAWC may not switch it. */
    class SwitchNeeded : Exception()

    class Problem(@StringRes val text: Int, val detail: String = "") : Exception(detail)

    /** A file for the other end. */
    class Part(val name: String, val size: Long, val open: () -> InputStream)

    private lateinit var app: Context
    private val lock = Any()

    @Volatile
    private var session: Session? = null
    private var scriptsReady = false

    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(context: Context) {
        app = context.applicationContext
    }

    fun isInstalled(rootfs: File): Boolean =
        java.nio.file.Files.exists(File(rootfs, "usr/bin/adb").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    private fun hasKey(id: String) = File(InstallationStore(app).rootfsDir(id), KEY).isFile

    fun isPaired(id: String): Boolean = id in prefs.getStringSet(PAIRED, emptySet()).orEmpty() && hasKey(id)

    private fun setPaired(id: String, on: Boolean) {
        val now = prefs.getStringSet(PAIRED, emptySet()).orEmpty()
        prefs.edit().putStringSet(PAIRED, if (on) now + id else now - id).apply()
    }

    /** After a TAWC that ended with the connection open; also once no distro has a key any more. */
    fun tidyUp() {
        synchronized(lock) {
            if (session == null) {
                checkBack()
                switchOff()
            }
            if (prefs.getBoolean(KEEPS_PAIRINGS, false) && InstallationStore(app).list().none { hasKey(it.id) }) letPairingsEnd()
        }
    }

    /**
     * Connected, or an exception that says what is missing. [onStep]: what
     * it waits for. [patience]: how long for wireless debugging to come up,
     * with a question of Android's to answer.
     */
    fun connect(inst: Installation, patience: Long = 40_000, onStep: (Int) -> Unit = {}) {
        synchronized(lock) {
            session?.let {
                if (it.alive() && it.installId == inst.id) return
                endSession()
            }
            if (!isPaired(inst.id)) throw PairingNeeded()
            onStep(R.string.debloater_step_connecting)
            val address = locate(patience, onStep)
            onStep(R.string.debloater_step_connecting)
            val s = spawn(inst, "shell $address '${app.applicationInfo.sourceDir}'")
            if (s.answer(0, HELLO_MS)?.error != null || !s.greeted) {
                val log = s.logTail()
                s.end()
                Log.w(TAG, "debloater: no connection: $log")
                if (REFUSED.containsMatchIn(log)) {
                    setPaired(inst.id, false)
                    throw PairingNeeded()
                }
                throw Problem(R.string.debloater_no_connection, log)
            }
            session = s
            prefs.getString(CHECK_WAS, null)?.let { was ->
                if (s.ask("check-back", was) == null) prefs.edit().remove(CHECK_WAS).commit()
            }
            if (!WirelessDebugging.canSwitch(app)) {
                s.ask("grant", app.packageName)?.let { Log.w(TAG, "debloater: may not switch wireless debugging: $it") }
            }
            if (WirelessDebugging.canSwitch(app) && WirelessDebugging.keepPairings(app)) {
                prefs.edit().putBoolean(KEEPS_PAIRINGS, true).apply()
            }
        }
    }

    /** What adb says when Android refuses the key. */
    private val REFUSED = Regex("failed to authenticate|unauthorized|CERTIFICATE|certificate", RegexOption.IGNORE_CASE)

    private fun locate(patience: Long, onStep: (Int) -> Unit): String {
        if (!WirelessDebugging.hasWifi(app)) throw Problem(R.string.debloater_no_wifi)
        if (WirelessDebugging.isOn(app)) {
            return WirelessDebugging.find(app, WirelessDebugging.CONNECT, 10_000) ?: throw Problem(R.string.debloater_not_found)
        }
        if (!WirelessDebugging.canSwitch(app)) {
            return WirelessDebugging.find(app, WirelessDebugging.CONNECT, 2_500) ?: throw SwitchNeeded()
        }
        prefs.edit().putBoolean(SWITCHED_ON, true).commit()
        WirelessDebugging.switch(app, true)
        // Still off: an Android that hides the switch. It may have been on before, so it stays on.
        if (!WirelessDebugging.isOn(app)) prefs.edit().remove(SWITCHED_ON).commit()
        val since = System.currentTimeMillis()
        return WirelessDebugging.find(app, WirelessDebugging.CONNECT, patience) {
            // Android switches it off again and asks, on a Wi-Fi it doesn't know yet.
            if (System.currentTimeMillis() - since > 1500 && !WirelessDebugging.isOn(app)) {
                onStep(R.string.debloater_step_network)
            }
        } ?: run {
            val refused = !WirelessDebugging.isOn(app)
            switchOff()
            throw Problem(if (refused) R.string.debloater_network_refused else R.string.debloater_not_found)
        }
    }

    /** Null when Android did it, else its reason. */
    fun change(app: AndroidApp, action: AppAction): String? = synchronized(lock) {
        val s = session?.takeIf { it.alive() } ?: throw Problem(R.string.debloater_no_connection)
        s.ask(if (action == AppAction.UNINSTALL && app.system) "uninstall-system" else action.verb, app.pkg)
    }

    /**
     * Installs [parts], one app, over an open connection. Null when Android
     * did it, else its reason. [skipCheck]: Google doesn't look at it.
     * [self]: it is TAWC, which ends with this and is opened again.
     * [onSent] counts the bytes, [onLast] comes before Android starts. What
     * isn't finished is dropped with the connection.
     */
    fun install(parts: List<Part>, skipCheck: Boolean, self: Boolean, onSent: (Long) -> Unit, onLast: () -> Unit): String? = synchronized(lock) {
        val s = session?.takeIf { it.alive() } ?: throw Problem(R.string.debloater_no_connection)
        val made = s.request("create", parts.sumOf { it.size }.toString())
        if (made.error != null) return made.error
        var before = 0L
        for (part in parts) {
            s.give("write", made.value, part) { onSent(before + it) }?.let { return it }
            before += part.size
        }
        onLast()
        if (skipCheck) checkOff(s)
        try {
            if (self) s.request("commit-self", "${made.value}:${app.packageName}", INSTALL_MS).error
            else s.request("commit", made.value, INSTALL_MS).error
        } finally {
            if (skipCheck && s.alive()) {
                val was = prefs.getString(CHECK_WAS, null)
                if (was == null || s.ask("check-back", was) == null) prefs.edit().remove(CHECK_WAS).commit()
            }
        }
    }

    /** The extra files of the installed [pkg] to where Android has them. */
    fun copyObb(pkg: String, files: List<Part>, onSent: (Long) -> Unit): String? = synchronized(lock) {
        val s = session?.takeIf { it.alive() } ?: throw Problem(R.string.debloater_no_connection)
        var before = 0L
        for (f in files) {
            s.give("obb", pkg, f) { onSent(before + it) }?.let { return it }
            before += f.size
        }
        null
    }

    /** Ends what [install] or [connect] is at, from another thread. */
    fun breakOff() {
        session?.kill()
    }

    /** When TAWC ends now, the helper puts it back; when that is gone too, [checkBack]. */
    private fun checkOff(s: Session) {
        val r = s.request("check-off", "x")
        if (r.error != null) Log.w(TAG, "install: Google's check stays on: ${r.error}")
        if (r.value.isNotEmpty() && r.value != "0") prefs.edit().putString(CHECK_WAS, r.value).commit()
    }

    /** After a TAWC that ended during an install, without a connection. */
    private fun checkBack() {
        val was = prefs.getString(CHECK_WAS, null) ?: return
        if (!WirelessDebugging.canSwitch(app)) return
        runCatching { android.provider.Settings.Global.putString(app.contentResolver, CHECK, was.takeIf { it != "null" }) }
            .onSuccess { prefs.edit().remove(CHECK_WAS).commit() }
            .onFailure { Log.w(TAG, "install: Google's check stays off", it) }
    }

    /** Bring TAWC's [task] to the front over the connection. */
    fun front(task: Int) {
        synchronized(lock) { session?.ask("front", task.toString())?.let { Log.w(TAG, "debloater: not to front: $it") } }
    }

    /** Pair with the [code] Android shows, at the [address] it shows it for. False: refused. */
    fun pair(inst: Installation, address: String, code: String): Boolean = synchronized(lock) {
        endSession()
        val s = spawn(inst, "pair $address")
        s.send(code)
        s.waitEnd(PAIR_MS)
        s.end()
        val ok = s.logTail().contains("Successfully paired")
        if (ok) setPaired(inst.id, true) else Log.w(TAG, "debloater: not paired: ${s.logTail()}")
        ok
    }

    /** Wireless debugging was off before the user switched it on for TAWC: it goes off with the connection. */
    fun switchOffLater() = prefs.edit().putBoolean(SWITCHED_ON, true).apply()

    fun isOpen(): Boolean = synchronized(lock) { session?.alive() == true || prefs.getBoolean(SWITCHED_ON, false) }

    fun close() {
        synchronized(lock) {
            endSession()
            checkBack()
            switchOff()
        }
    }

    /**
     * TAWC deletes its key in [inst], and Android its entry for it. False:
     * Android couldn't be reached, so its list keeps an entry that no
     * longer opens anything.
     */
    fun forget(inst: Installation): Boolean = synchronized(lock) {
        val key = File(InstallationStore(app).rootfsDir(inst.id), KEY)
        val public = File(key.path + ".pub")
        val gone = try {
            val name = ShellWire.fingerprint(public.readText())
            connect(inst, patience = 8_000)
            val s = session
            // Android ends the connection with the entry, mostly before the answer.
            try {
                s?.ask("unpair", name) == null
            } catch (e: Problem) {
                s?.alive() != true
            }
        } catch (e: PairingNeeded) {
            // Its entry is gone already.
            true
        } catch (e: Exception) {
            Log.w(TAG, "debloater: not unpaired: ${e.message}")
            false
        }
        close()
        for (f in listOf(key, public)) f.delete()
        setPaired(inst.id, false)
        tidyUp()
        gone
    }

    private fun letPairingsEnd() {
        if (WirelessDebugging.canSwitch(app)) runCatching { WirelessDebugging.letPairingsEnd(app) }
        prefs.edit().remove(KEEPS_PAIRINGS).apply()
    }

    private fun switchOff() {
        if (!prefs.getBoolean(SWITCHED_ON, false)) return
        if (WirelessDebugging.canSwitch(app)) {
            runCatching { WirelessDebugging.switch(app, false) }
                .onFailure { Log.w(TAG, "debloater: can't switch wireless debugging off", it) }
        }
        prefs.edit().remove(SWITCHED_ON).commit()
    }

    private fun endSession() {
        session?.end()
        session = null
    }

    private class Session(val installId: String, val proc: java.lang.Process, val pid: Int) {
        private val replies = LinkedBlockingQueue<ShellWire.Reply>()
        private val log = ArrayDeque<String>()
        private var lastId = 0

        @Volatile
        var greeted = false

        fun alive() = proc.isAlive

        fun logTail(): String = synchronized(log) { log.joinToString("\n") }

        fun onLine(line: String) {
            val r = ShellWire.parse(line)
            if (r == null) {
                synchronized(log) {
                    log.addLast(line)
                    while (log.size > 30) log.removeFirst()
                }
                return
            }
            if (r.id == 0) greeted = true
            replies.add(r)
        }

        fun send(line: String) {
            runCatching {
                proc.outputStream.write((line + "\n").toByteArray())
                proc.outputStream.flush()
            }
        }

        fun answer(id: Int, timeoutMs: Long): ShellWire.Reply? {
            val end = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return null
                val r = replies.poll(minOf(left, 200), TimeUnit.MILLISECONDS)
                if (r?.id == id) return r
                if (r == null && !alive() && replies.isEmpty()) return null
            }
        }

        private fun new(verb: String, target: String) = ShellWire.Request(++lastId, verb, Process.myUid() / 100_000, target)

        fun ask(verb: String, target: String): String? = request(verb, target).error

        fun request(verb: String, target: String, timeoutMs: Long = ANSWER_MS): ShellWire.Reply {
            val r = new(verb, target)
            send(r.line())
            return answer(r.id, timeoutMs) ?: throw Problem(R.string.debloater_connection_lost, logTail())
        }

        /** [part] for [to]; its bytes follow the request. */
        fun give(verb: String, to: String, part: Part, onSent: (Long) -> Unit): String? {
            val r = new(verb, "$to:${part.size}:${part.name}")
            send(r.line())
            try {
                part.open().use { from ->
                    val buffer = ByteArray(64 * 1024)
                    var sent = 0L
                    while (sent < part.size) {
                        val n = from.read(buffer, 0, minOf(part.size - sent, buffer.size.toLong()).toInt())
                        if (n < 0) throw IOException("${part.name} ended early")
                        proc.outputStream.write(buffer, 0, n)
                        sent += n
                        onSent(sent)
                    }
                    proc.outputStream.flush()
                }
            } catch (e: IOException) {
                // The other end waits for the rest: only its end helps.
                kill()
                throw Problem(R.string.debloater_connection_lost, listOf(logTail(), e.message.orEmpty()).filter { it.isNotBlank() }.joinToString("\n"))
            }
            return (answer(r.id, ANSWER_MS) ?: throw Problem(R.string.debloater_connection_lost, logTail())).error
        }

        fun waitEnd(ms: Long): Boolean = proc.waitFor(ms, TimeUnit.MILLISECONDS)

        /** The end of its input ends the helper, then adb and its server. */
        fun end() {
            runCatching { proc.outputStream.close() }
            val sid = ProcSession.of(pid) ?: pid
            if (waitEnd(2_000) && ProcSession.pids(sid).isEmpty()) return
            kill(sid)
        }

        /** The helper sees its input end, whatever it is at. */
        fun kill(sid: Int = ProcSession.of(pid) ?: pid) {
            for (p in ProcSession.pids(sid)) ProcSession.signal(p, OsConstants.SIGKILL)
        }
    }

    /**
     * link.sh with [args], on a thread that stays until it ends: tawcroot
     * has the kernel end it with the thread that started it.
     */
    private fun spawn(inst: Installation, args: String): Session {
        val method = InstallationMethod.forKey(app, inst.method) as? TawcrootMethod ?: throw Problem(R.string.launcher_builtin_unavailable)
        val rootfs = InstallationStore(app).rootfsDir(inst.id)
        if (!isInstalled(rootfs)) throw Problem(R.string.debloater_no_adb)
        if (!scriptsReady) {
            AppCatalog.syncGuestFiles(app)
            scriptsReady = true
        }
        val name = DistroRegistry.displayLabel(inst).replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').ifEmpty { "distro" }
        val started = CompletableFuture<Session>()
        thread(name = "tawc-debloater-adb", isDaemon = true) {
            val proc = try {
                // direct: past the distro's ZeroTier networks, this never leaves the device.
                method.startInside(rootfs.path, "TAWC_DEBLOATER_NAME=$name exec bash $SCRIPT $args", null, direct = true)
            } catch (e: Exception) {
                started.completeExceptionally(e)
                return@thread
            }
            val s = Session(inst.id, proc, MethodRunHelper.pidOf(proc))
            GuestServices.add(s.pid)
            started.complete(s)
            runCatching { proc.inputStream.bufferedReader().forEachLine(s::onLine) }
            runCatching { proc.waitFor() }
            GuestServices.remove(s.pid)
        }
        return try {
            started.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw Problem(R.string.debloater_no_connection, e.cause?.message.orEmpty())
        }
    }
}
