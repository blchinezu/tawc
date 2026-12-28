package me.phie.tawc.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.AppInstallRuns
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ops.MutableOperation
import me.phie.tawc.ops.OperationProgress
import me.phie.tawc.ops.OperationStage
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.session.SessionWake
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.tasks.RealProcFs
import me.phie.tawc.tasks.executableMappings
import me.phie.tawc.zerotier.ZeroTier
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Why something from another device isn't here yet. */
enum class SyncHold(val text: Int) {
    /** Nothing is in the way: next, or under way. */
    NOW(R.string.sync_hold_now),
    BUSY(R.string.sync_hold_busy),
    /** Until a home or an app opens after Exit. */
    EXITED(R.string.sync_hold_exited),
    LOCKED(R.string.sync_hold_locked),
    RUNNING(R.string.sync_hold_running),
    NETWORKS(R.string.sync_hold_networks),
    OFFLINE(R.string.sync_hold_offline),
    MOBILE(R.string.sync_hold_mobile),
    ZEROTIER(R.string.sync_hold_zerotier),
    ASK(R.string.sync_hold_ask),
}

/** What the user is asked before installs go on. [id] tells one from the next. */
sealed interface SyncQuestion {
    val id: String

    /** [SyncConfig.askInstalls], or an install was stopped. */
    data class Go(override val id: String, val jobs: List<AppSync.Job>) : SyncQuestion

    /** [bytes]: null when it can't be told. */
    data class Mobile(override val id: String, val jobs: List<AppSync.Job>, val bytes: Long?, val roaming: Boolean) : SyncQuestion

    /** The distro's network that carries all its traffic isn't connected. */
    data class Network(override val id: String, val jobs: List<AppSync.Job>, val network: String) : SyncQuestion

    /** Doing [job] removes [others] too. */
    data class Along(override val id: String, val job: AppSync.Job, val others: List<String>) : SyncQuestion
}

/** The lines of `TAWC_REPORT` (assets/apps/_lib/common.sh). */
class RunReport(text: String) {
    /** The last stage is a download, which may be cut off. */
    val downloading: Boolean
    val current: String?
    val ok = LinkedHashSet<String>()
    val failed = LinkedHashSet<String>()
    val unavailable = LinkedHashSet<String>()
    val removes = LinkedHashMap<String, List<String>>()
    val takes = ArrayList<String>()

    init {
        var stage = ""
        var at: String? = null
        for (line in text.lines()) {
            val words = line.trim().split(' ').filter { it.isNotEmpty() }
            val id = words.getOrNull(1) ?: continue
            when (words[0]) {
                "stage" -> stage = id
                "begin" -> at = id
                "ok" -> ok += id
                "failed" -> failed += id
                "unavailable" -> unavailable += id
                "removes" -> removes[id] = words.drop(2)
                "takes" -> takes += words.drop(1)
            }
        }
        downloading = stage == "download"
        current = at
    }
}

/** The network the phone's own traffic takes, as far as an install cares. */
internal data class Uplink(val there: Boolean, val metered: Boolean, val roaming: Boolean) {
    companion object {
        @Suppress("DEPRECATION")
        fun now(context: Context): Uplink {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val best = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }.filter {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }.maxByOrNull {
                when {
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                    it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    else -> 1
                }
            } ?: return Uplink(there = false, metered = false, roaming = false)
            val metered = !best.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                !best.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
            return Uplink(true, metered, !best.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
        }
    }
}

/**
 * Installs and removes in a distro what other devices did, in the
 * background and one distro at a time (notes/sync.md, "Apps and packages"). What is
 * to be done comes from each [SyncPass]; what came of it goes back into the
 * state. [look] and the answers run on the engine's thread.
 */
internal class SyncInstalls(
    private val app: Context,
    private val store: InstallationStore,
    private val catalog: () -> List<CatalogApp>,
    /** Changes a distro's state, on the engine's thread, and waits for it. */
    private val change: (id: String, (SyncState) -> SyncState) -> Unit,
    private val again: (delayMs: Long) -> Unit,
    /** An app came or went. */
    private val appsChanged: () -> Unit,
) {
    class Work(
        val inst: Installation,
        val distro: Distro,
        val config: SyncConfig,
        val state: SyncState,
        val jobs: List<AppSync.Job>,
        /** A change of the distro's networks comes first. */
        val networksWait: Boolean,
    ) {
        val id: String get() = inst.id
        val family: String get() = distro.appFamily!!
    }

    class Look(val holds: Map<String, SyncHold>, val question: SyncQuestion?)

    /** What the user agreed to, until TAWC stops. */
    private class Consent {
        val go: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val mobile: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val direct: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val along: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    private val main = Handler(Looper.getMainLooper())
    private val method = TawcrootMethod(app)

    /** A process in a distro ends with the thread that started it, so one thread stays. */
    private val runner = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-sync-install").apply { isDaemon = true } }

    @Volatile
    private var running: Run? = null
    private val consents = ConcurrentHashMap<String, Consent>()
    private val failedNow = ConcurrentHashMap.newKeySet<String>()
    private val sizes = ConcurrentHashMap<String, Long>()
    private var sizing: String? = null

    /** After Exit nothing is installed in a distro until it is opened again. */
    @Volatile
    private var exited = false
    /** The same for one distro's Exit. */
    private val exitedIn = ConcurrentHashMap.newKeySet<String>()
    private val openedSince = ConcurrentHashMap.newKeySet<String>()

    private fun mark(j: AppSync.Job) = "${j.key}@${j.item.time}/${j.item.by}"

    private fun consent(id: String) = consents.getOrPut(id) { Consent() }

    /** A home or app of [id] opened. */
    fun opened(id: String) {
        openedSince += id
        failedNow.removeAll { it.startsWith("$id ") }
    }

    fun onExit() {
        openedSince.clear()
        exited = true
        running?.stop()
    }

    /** [id]'s own Exit. */
    fun onExit(id: String) {
        openedSince -= id
        exitedIn += id
        running?.takeIf { it.work.id == id }?.stop()
    }

    /** Sync was turned off in [id], or it is gone. */
    fun end(id: String) {
        running?.takeIf { it.work.id == id }?.end()
    }

    fun isRunning(id: String): Boolean = running?.work?.id == id

    /** Decides what happens now with [work]'s jobs, and starts it. */
    fun look(work: Work): Look {
        val c = consent(work.id)
        val along = work.jobs.filter { it.before?.outcome == Applied.Outcome.TAKES_OTHERS && mark(it) !in c.along }
        val alongQuestion = along.firstOrNull()?.let {
            SyncQuestion.Along("along ${mark(it)}", it, work.state.along[it.key].orEmpty())
        }
        val todo = work.jobs.filter { j ->
            when (j.before?.outcome) {
                null -> true
                Applied.Outcome.FAILED -> j.before.tries < MAX_TRIES && "${work.id} ${mark(j)}" !in failedNow
                Applied.Outcome.TAKES_OTHERS -> mark(j) in c.along
                Applied.Outcome.UNAVAILABLE, Applied.Outcome.SKIPPED -> false
            }
        }
        if (todo.isEmpty()) return Look(emptyMap(), alongQuestion)
        fun all(hold: SyncHold, question: SyncQuestion? = null) = Look(todo.associate { it.key to hold }, question ?: alongQuestion)

        running?.let { r ->
            return all(if (r.work.id == work.id) SyncHold.NOW else SyncHold.BUSY)
        }
        if ((exited || work.id in exitedIn) && work.id !in openedSince) return all(SyncHold.EXITED)
        if (busy(work.id)) {
            again(BUSY_RETRY_MS)
            return all(SyncHold.BUSY)
        }
        if ((work.config.askInstalls || work.state.ask) && todo.any { mark(it) !in c.go }) {
            return all(SyncHold.ASK, SyncQuestion.Go("go ${todo.map(::mark).sorted()}", todo))
        }
        val open = onMain { DistroLock.allows(app, work.inst) } ?: false
        if (!open && !DistroLock.hasPrograms(app, work.inst)) return all(SyncHold.LOCKED)

        val holds = HashMap<String, SyncHold>()
        val programs = if (todo.any { !it.install && !it.isRepo }) inUse(work.inst) else emptySet()
        val removals = todo.filter { !it.install && !it.isRepo }.filter { j ->
            (!runs(work, j, programs)).also { if (!it) holds[j.key] = SyncHold.RUNNING }
        }
        val repos = todo.filter { it.isRepo }
        var installs = todo.filter { it.install && !it.isRepo }
        var question: SyncQuestion? = null
        var direct = false
        if (installs.isNotEmpty()) {
            fun hold(h: SyncHold) {
                for (j in installs) holds[j.key] = h
                installs = emptyList()
            }
            val uplink = Uplink.now(app)
            val way = way(work.id, installs.all { mark(it) in c.direct })
            when {
                work.networksWait -> hold(SyncHold.NETWORKS)
                !uplink.there -> hold(SyncHold.OFFLINE)
                way == Way.ASK -> {
                    val net = ZeroTier.routeAllNetworkFor(work.id)?.label.orEmpty()
                    question = SyncQuestion.Network("network ${installs.map(::mark).sorted()}", installs, net)
                    hold(SyncHold.ZEROTIER)
                }
                uplink.metered && (uplink.roaming || !Settings.syncOverMobile) && installs.any { mark(it) !in c.mobile } -> {
                    val ids = installs.map(::mark).sorted().toString()
                    val size = sizes["${work.id} $ids"]
                    if (size == null) {
                        measure(work, installs, "${work.id} $ids")
                    } else {
                        question = SyncQuestion.Mobile(
                            "mobile ${uplink.roaming} $ids", installs, size.takeIf { it > 0 }, uplink.roaming,
                        )
                    }
                    hold(SyncHold.MOBILE)
                }
                else -> direct = way == Way.DIRECT
            }
        }
        if (removals.isNotEmpty() || repos.isNotEmpty() || installs.isNotEmpty()) {
            for (j in removals + repos + installs) holds[j.key] = SyncHold.NOW
            start(work, removals, repos, installs, direct)
        }
        return Look(holds, question ?: alongQuestion)
    }

    private enum class Way { NORMAL, DIRECT, ASK }

    /**
     * How installs in [id] get out. ZeroTier networks are never connected
     * for them; one that carries everything is only gone around when the
     * user says so, or where it is off for the Wi-Fi anyway.
     */
    private fun way(id: String, directOk: Boolean): Way {
        if (ZeroTier.isReady(id)) return Way.NORMAL
        val net = ZeroTier.routeAllNetworkFor(id) ?: return Way.DIRECT
        return if (directOk || net.id in ZeroTier.state.value.wifiMatched) Way.DIRECT else Way.ASK
    }

    /** Something else works on the distro. */
    private fun busy(id: String): Boolean =
        DistroBusy.isBusy(id) || listOf("install", "import", "uninstall", "export").any { OperationsRegistry.get("$it:$id") != null } ||
            onMain { AppInstallRuns.running(id) != null } != false

    /** The files programs of [inst] run, as the distro sees them: from their command lines and what they have mapped. */
    private fun inUse(inst: Installation): Set<String> = runCatching {
        val root = "/${inst.id}/rootfs/"
        val files = HashSet<String>()
        for (p in GuestServices.withoutServices(ProcessScanner.scan(app, listOf(inst)).processes)) {
            // A script is only on the command line.
            p.guestCommand.split(' ').filterTo(files) { it.startsWith("/") }
            RealProcFs.maps(p.pid)?.use { maps ->
                executableMappings(maps) { path ->
                    val at = path.indexOf(root)
                    if (at >= 0) files += path.substring(at + root.length - 1).removeSuffix(" (deleted)")
                    false
                }
            }
        }
        files
    }.getOrDefault(emptySet())

    /** Whether something of the app [j] removes is open. */
    private fun runs(work: Work, j: AppSync.Job, inUse: Set<String>): Boolean {
        if (inUse.isEmpty()) return false
        val rootfs = store.rootfsDir(work.id)
        val cat = if (j.isApp) catalog().firstOrNull { it.id == j.name } else null
        val pkg = if (j.isApp) cat?.mainPackage(work.family) else j.name
        val files = pkg?.let { Inventory.filesOf(rootfs, work.family, it, parts = true) }.orEmpty() + cat?.installed?.get(work.family).orEmpty()
        // A program from outside the package manager has a folder of its own.
        val folders = if (pkg == null) files.filter { it.startsWith("/opt/") }.map { "/opt/" + it.split('/')[2] + "/" }.toSet() else emptySet()
        return inUse.any { f -> f in files || "/usr$f" in files || f.removePrefix("/usr") in files || folders.any { f.startsWith(it) } }
    }

    // --- Answers -------------------------------------------------------------

    /** [keys]: those of [q]'s jobs the user wants; the others stay as they are here. */
    fun go(id: String, q: SyncQuestion.Go, keys: Set<String>) {
        val c = consent(id)
        val (yes, no) = q.jobs.partition { it.key in keys }
        c.go += yes.map(::mark)
        change(id) { s -> s.copy(applied = s.applied + no.associate { it.key to skipped(s, it) }, ask = false) }
    }

    fun mobile(id: String, jobs: List<AppSync.Job>) {
        consent(id).mobile += jobs.map(::mark)
    }

    fun direct(id: String, jobs: List<AppSync.Job>) {
        consent(id).direct += jobs.map(::mark)
    }

    fun along(id: String, q: SyncQuestion.Along, yes: Boolean) {
        if (yes) consent(id).along += mark(q.job)
        else change(id) { s -> s.copy(applied = s.applied + (q.job.key to skipped(s, q.job))) }
    }

    fun skip(id: String, job: AppSync.Job) = change(id) { s -> s.copy(applied = s.applied + (job.key to skipped(s, job))) }

    fun retry(id: String, job: AppSync.Job) {
        failedNow -= "$id ${mark(job)}"
        change(id) { s ->
            val a = s.applied[job.key] ?: Applied()
            s.copy(applied = s.applied + (job.key to a.copy(version = null, outcome = null, tries = 0)))
        }
    }

    private fun skipped(s: SyncState, j: AppSync.Job) =
        Applied(version = j.item.version, hash = s.applied[j.key]?.hash, outcome = Applied.Outcome.SKIPPED)

    // --- Runs ----------------------------------------------------------------

    /** What [installs] download, by the package lists that are there; 0: unknown. */
    private fun measure(work: Work, installs: List<AppSync.Job>, key: String) {
        if (sizing != null) return
        sizing = key
        runner.execute {
            val bytes = runCatching {
                AppCatalog.syncGuestFiles(app)
                val out = inside(work, "sync.sh ${work.family} estimate ${installs.joinToString(" ") { runId(it) }}")
                // The apps from outside the package manager: an archive is well under half of what it unpacks to.
                val archives = installs.mapNotNull { j -> catalog().firstOrNull { j.isApp && it.id == j.name && it.removable } }
                    .sumOf { (it.size[work.family] ?: 0) * 400_000L }
                (Regex("bytes (\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: 0) + archives
            }.getOrDefault(0L)
            sizes[key] = bytes
            sizing = null
            again(0)
        }
    }

    /** Output of a short script, without a network of its own. */
    private fun inside(work: Work, script: String): String {
        val proc = method.startInside(store.rootfsDir(work.id).path, "exec bash ${AppCatalog.GUEST_DIR}/$script </dev/null 2>/dev/null", null)
        val pid = MethodRunHelper.pidOf(proc)
        GuestServices.add(pid)
        try {
            return MethodRunHelper.collectProcess(proc, onLine = null).output
        } finally {
            GuestServices.remove(pid)
        }
    }

    private fun runId(j: AppSync.Job) = if (j.isApp) j.name else "pkg:${j.name}"

    private fun start(work: Work, removals: List<AppSync.Job>, repos: List<AppSync.Job>, installs: List<AppSync.Job>, direct: Boolean) {
        val run = Run(work, removals, repos, installs, direct)
        running = run
        runner.execute {
            try {
                run.go()
            } catch (t: Throwable) {
                Log.w(TAG, "sync: installs in ${work.id} failed", t)
            } finally {
                running = null
                again(500)
            }
        }
    }

    private inner class Run(
        val work: Work,
        val removals: List<AppSync.Job>,
        val repos: List<AppSync.Job>,
        val installs: List<AppSync.Job>,
        val direct: Boolean,
    ) {
        private val rootfs = store.rootfsDir(work.id)
        private val report = File(rootfs, REPORT.trimStart('/'))
        private val stopFile = File(report.path + ".stop")
        private val log = MutableSharedFlow<String>(replay = 2000, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private val op = MutableOperation(
            "sync:${work.id}", app.getString(R.string.sync_run_title, DistroRegistry.displayLabel(work.inst)), log, cancelHandler = ::cancel,
        )
        private val catalogNow = catalog()

        @Volatile private var process: Process? = null
        /** By the user: asks before the next time. */
        @Volatile private var cancelled = false
        /** The network changed to one the user has to be asked about. */
        @Volatile private var cut = false
        @Volatile private var exit = false

        private val over: Boolean get() = cancelled || cut || exit

        /** Exit kills what runs. */
        fun stop() {
            exit = true
        }

        fun end() {
            exit = true
            interrupt()
        }

        private fun cancel() {
            cancelled = true
            say(app.getString(R.string.sync_run_stopping))
            interrupt()
        }

        /** Ends a download at once; packages being put in place are finished first. */
        private fun interrupt() {
            val pid = process?.let { MethodRunHelper.pidOf(it) } ?: return
            runCatching { stopFile.writeText("") }
            if (!read().downloading || pid <= 0) return
            // The shell leads a session of its own; apt and pacman are in its group.
            runCatching { Os.kill(-pid, OsConstants.SIGTERM) }
            main.postDelayed({ if (process?.isAlive == true && read().downloading) runCatching { Os.kill(-pid, OsConstants.SIGKILL) } }, 5_000)
        }

        private fun read() = RunReport(runCatching { report.readText() }.getOrDefault(""))

        private fun say(message: String) = op.publish(OperationProgress(OperationStage.RUNNING, message))

        private fun name(j: AppSync.Job) = SyncNames.of(app, j, catalogNow)

        fun go() {
            OperationsRegistry.register(op)
            val hold = SessionHolds.acquire(Reason.Command(app.getString(R.string.sync_run_label), work.id))
            onMain { SessionWake.hold(op) }
            var ok = false
            try {
                AppCatalog.syncGuestFiles(app)
                removals.forEachIndexed { i, j -> if (!over) remove(j, i) }
                for (j in repos) if (!over) repo(j)
                if (installs.isNotEmpty() && !over) install()
                ok = true
            } finally {
                report.delete()
                stopFile.delete()
                op.publish(OperationProgress(if (ok && !over) OperationStage.DONE else OperationStage.FAILED, app.getString(R.string.sync_run_done)))
                OperationsRegistry.unregister(op.id)
                main.post { SessionWake.release(op) }
                hold.release()
                if (cancelled) change(work.id) { it.copy(ask = true) }
            }
        }

        /** Runs one of the scripts in assets/apps to its end; its exit status. */
        private fun script(command: String, env: String = ""): Int {
            report.delete()
            stopFile.delete()
            val line = "export TAWC_REPORT=$REPORT $env; exec bash ${AppCatalog.GUEST_DIR}/$command </dev/null 2>&1"
            val proc = method.startInside(rootfs.path, line, null, direct)
            process = proc
            val pid = MethodRunHelper.pidOf(proc)
            GuestServices.add(pid)
            try {
                proc.inputStream.bufferedReader().useLines { lines -> lines.forEach { log.tryEmit(it) } }
                return proc.waitFor()
            } finally {
                process = null
                GuestServices.remove(pid)
            }
        }

        private fun done(j: AppSync.Job, outcome: Applied.Outcome? = null, others: List<String> = emptyList()) {
            if (outcome == Applied.Outcome.FAILED) failedNow += "${work.id} ${mark(j)}"
            change(work.id) { s ->
                val a = s.applied[j.key]
                val hash = when {
                    outcome != null -> a?.hash
                    j.install -> AppSync.hashOf(j.item.data!!)
                    else -> null
                }
                val tries = if (outcome == Applied.Outcome.FAILED) (j.before?.tries ?: 0) + 1 else 0
                s.copy(
                    applied = s.applied + (j.key to Applied(version = j.item.version, hash = hash, outcome = outcome, tries = tries)),
                    along = if (others.isEmpty()) s.along - j.key else s.along + (j.key to others),
                )
            }
            if (outcome == null) appsChanged()
        }

        private fun remove(j: AppSync.Job, index: Int) {
            say(app.getString(R.string.sync_run_removing, name(j)))
            val target = target(j) ?: return done(j, Applied.Outcome.FAILED)
            val going = removals.drop(index + 1).mapNotNull { r -> target(r)?.takeIf { it.startsWith("package ") }?.split(' ')?.get(1) }
            val along = j.before?.outcome == Applied.Outcome.TAKES_OTHERS
            val env = "TAWC_GOING='${going.joinToString(" ")}'" + if (along) " TAWC_TAKE_ALONG=1" else ""
            val exit = script("uninstall.sh ${work.family} $target", env)
            val takes = read().takes
            when {
                exit == 0 -> done(j)
                over -> {}
                takes.isNotEmpty() -> done(j, Applied.Outcome.TAKES_OTHERS, takes)
                else -> done(j, Applied.Outcome.FAILED)
            }
        }

        /** uninstall.sh's arguments; null: not something this TAWC knows. */
        private fun target(j: AppSync.Job): String? {
            // As from the tile's menu (AppsPane): the distro's base stays.
            val protected = (work.distro.basePackages + if (work.family == "arch") listOf("base") else emptyList()).distinct()
            val pkg = if (j.isApp) {
                val a = catalogNow.firstOrNull { it.id == j.name } ?: return null
                if (a.removable) return "app ${a.id}"
                val main = a.mainPackage(work.family) ?: return null
                val going = removals.map { it.key }.toSet()
                val shared = catalogNow.any { o ->
                    o.id != a.id && o.mainPackage(work.family) == main && o.isInstalledIn(rootfs, work.family) && SyncKey.APP + o.id !in going
                }
                if (shared) return "part ${a.id}"
                main
            } else {
                j.name
            }
            if (!Inventory.PACKAGE_NAME.matches(pkg) || pkg in protected) return null
            return "package $pkg ${protected.joinToString(" ")}"
        }

        private fun repo(j: AppSync.Job) {
            say(app.getString(R.string.sync_run_repo, j.name))
            val repos = Repos(rootfs, work.family, emptySet())
            try {
                if (j.install) {
                    val data = JSONObject(j.item.data!!)
                    (data.opt("keys") as? String)?.let { keys ->
                        val f = File(rootfs, KEYS.trimStart('/'))
                        f.writeText(keys)
                        val exit = script("sync.sh arch trust $KEYS")
                        f.delete()
                        if (over) return
                        check(exit == 0) { "keys not accepted" }
                    }
                    repos.write(j.name, data)
                } else {
                    repos.remove(j.name)
                }
                done(j)
                // It may have what wasn't to be had before.
                change(work.id) { s ->
                    s.copy(applied = s.applied.mapValues { (_, a) -> if (a.outcome == Applied.Outcome.UNAVAILABLE) a.copy(version = null, outcome = null) else a })
                }
            } catch (t: Exception) {
                Log.w(TAG, "sync: repository ${j.name}: $t")
                done(j, Applied.Outcome.FAILED)
            }
        }

        private fun install() {
            val apps = catalogNow.filter { it.supports(work.family, work.distro.key) }
            val (known, unknown) = installs.partition { j ->
                if (j.isApp) apps.any { it.id == j.name } else Inventory.PACKAGE_NAME.matches(j.name)
            }
            for (j in unknown) done(j, Applied.Outcome.UNAVAILABLE)
            if (known.isEmpty()) return
            val here = apps.filter { it.isInstalledIn(rootfs, work.family) }.map { it.id }.toSet()
            val wanted = known.filter { it.isApp }.map { it.name }.toSet()
            val byId = known.associateBy { runId(it) }
            // Those that would remove something go last and one by one, with the user's word for it.
            val (risky, plain) = byId.keys.partition { byId.getValue(it).before?.outcome == Applied.Outcome.TAKES_OTHERS }
            val order = AppCatalog.installOrder(apps, wanted - risky.toSet(), here - wanted) + plain.filter { it.startsWith("pkg:") }
            if (order.isNotEmpty()) install(order, byId, "")
            for (id in risky) if (!over) install(listOf(id), byId, "TAWC_REMOVE_OK=1")
        }

        private fun install(order: List<String>, jobs: Map<String, AppSync.Job>, env: String) {
            fun label(id: String) = jobs[id]?.let(::name) ?: catalogNow.firstOrNull { it.id == id }?.name ?: id.removePrefix("pkg:")
            say(app.getString(R.string.sync_run_preparing, order.joinToString { label(it) }))
            val finished = CountDownLatch(1)
            val watch = Thread({
                while (!finished.await(1, TimeUnit.SECONDS)) {
                    val r = read()
                    val at = r.current
                    if (!over) say(
                        if (at == null || at !in order) app.getString(R.string.sync_run_preparing, order.joinToString { label(it) })
                        else app.getString(R.string.sync_run_installing, order.indexOf(at) + 1, order.size, label(at)),
                    )
                    if (r.downloading && !over && !allowed()) {
                        cut = true
                        interrupt()
                    }
                }
            }, "tawc-sync-watch").apply { isDaemon = true }
            watch.start()
            try {
                script("run.sh ${work.family} ${order.joinToString(" ")}", env)
            } finally {
                finished.countDown()
                watch.join()
            }
            val r = read()
            val offline = !Uplink.now(app).there
            for ((id, j) in jobs) {
                if (id !in order) continue
                when {
                    id in r.ok -> done(j)
                    id in r.unavailable -> done(j, Applied.Outcome.UNAVAILABLE)
                    // Cut off, not refused: goes on where the next run starts.
                    over || offline -> {}
                    id in r.removes -> done(j, Applied.Outcome.TAKES_OTHERS, r.removes.getValue(id))
                    else -> done(j, Applied.Outcome.FAILED)
                }
            }
            val failed = if (over || offline) emptyList() else order.filter { it in jobs && it !in r.ok && it !in r.unavailable && it !in r.removes }
            if (failed.isNotEmpty()) SyncAlerts.failed(app, work.inst, failed.map(::label))
        }

        /** Whether the download may go on over the network the phone is on now. */
        private fun allowed(): Boolean {
            val uplink = Uplink.now(app)
            if (!uplink.there) return true  // A moment without: apt and pacman wait and try again.
            val c = consent(work.id)
            if (uplink.metered && (uplink.roaming || !Settings.syncOverMobile) && installs.any { mark(it) !in c.mobile }) return false
            return if (direct) way(work.id, installs.all { mark(it) in c.direct }) != Way.ASK else ZeroTier.isReady(work.id)
        }
    }

    /** [block] on the main thread; null if that didn't answer. */
    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val done = CountDownLatch(1)
        var out: T? = null
        main.post {
            try {
                out = block()
            } finally {
                done.countDown()
            }
        }
        return if (done.await(5, TimeUnit.SECONDS)) out else null
    }

    private companion object {
        const val TAG = "tawc"
        const val REPORT = "/tmp/tawc-sync-report"
        const val KEYS = "/tmp/tawc-sync-keys"
        const val MAX_TRIES = 3
        const val BUSY_RETRY_MS = 20_000L
    }
}

/** What things are called for the user. */
object SyncNames {
    fun of(context: Context, job: AppSync.Job, catalog: List<CatalogApp>): String = when {
        job.isApp -> catalog.firstOrNull { it.id == job.name }?.name ?: job.name
        job.isRepo -> context.getString(R.string.sync_name_repo, job.name.substringBeforeLast('.'))
        else -> job.name
    }
}
