package me.phie.tawc.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings.Global
import android.system.Os
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.AppUninstall
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.battery.AppPower
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.Folders
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.EntryShortcuts
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockPassword
import me.phie.tawc.notify.SessionBus
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.zerotier.ZeroTier
import me.phie.tawc.zerotier.ZtNetwork
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** How a distro's sync stands, for its screen. */
data class SyncStatus(
    /** Why nothing goes in or out, or null. */
    val paused: Paused? = null,
    /** Names of the other devices in the folder. */
    val devices: List<String> = emptyList(),
    /** One of them has a newer TAWC. */
    val tooNew: Boolean = false,
    /** Apps, packages and repositories that aren't here as they should be. */
    val jobs: List<AppSync.Job> = emptyList(),
    val holds: Map<String, SyncHold> = emptyMap(),
    /** Changed networks wait until nothing runs in the distro. */
    val networksWait: Boolean = false,
    /** Remote folders do too. */
    val foldersWait: Boolean = false,
    val question: SyncQuestion? = null,
    val passphrase: Shared = Shared.YES,
    /** Entry ids of SSH tiles whose passwords wait for the passphrase. */
    val passwordsWait: Set<String> = emptySet(),
    /** When it last looked, 0: not yet. */
    val lookedAt: Long = 0,
) {
    /** Whether the other devices have the same passphrase as this one. */
    enum class Shared {
        YES,
        /** One of them has another. */
        NO,
        /** One of them still has the one that was replaced here. */
        NOT_YET,
    }

    enum class Paused(val text: Int) {
        NO_PASSPHRASE(R.string.sync_paused_passphrase),
        /** The distro with the folder is gone. */
        NO_DISTRO(R.string.sync_paused_distro),
        NO_FOLDER(R.string.sync_paused_folder),
        /** The bind needs file access, which TAWC doesn't have any more. */
        NO_ACCESS(R.string.sync_paused_access),
        READ_ONLY(R.string.sync_paused_read_only),
        NOT_WRITABLE(R.string.sync_paused_write),
    }
}

/**
 * Keeps distros the same as their share in a folder (notes/sync.md), which
 * something else, Syncthing usually, carries between devices; everything
 * in it is encrypted ([ShareBox]). Looks when a
 * file there or here changes and when a screen of TAWC comes up; does
 * nothing at all while no distro has sync on.
 *
 * Everything runs on one thread ([worker]); what the screens call hands over
 * to it.
 */
object SyncEngine {
    private const val TAG = "tawc"
    private const val LATER_MS = 4 * 3600_000L
    private const val WATCHED = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or
        FileObserver.CREATE or FileObserver.DELETE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    private val PACKAGE_MANAGERS = setOf("apt", "apt-get", "aptitude", "dpkg", "synaptic", "unattended-upgr", "packagekitd", "pacman", "pamac")

    private lateinit var app: Context
    private lateinit var store: InstallationStore
    private lateinit var launcher: LauncherStore
    private lateinit var folders: FolderStore
    private lateinit var installs: SyncInstalls
    private lateinit var passphrase: Passphrase.Store
    private lateinit var lockPassword: LockPassword
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var thread: Thread? = null
    private val worker = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "tawc-sync").also {
            it.isDaemon = true
            thread = it
        }
    }

    /** Some distro has sync on. */
    @Volatile
    private var on = false
    private var next: ScheduledFuture<*>? = null
    private var listening: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val _status = MutableStateFlow<Map<String, SyncStatus>>(emptyMap())
    /** By distro; only those with sync on. */
    val status: StateFlow<Map<String, SyncStatus>> = _status.asStateFlow()

    private val _changes = MutableStateFlow(0)
    /** Bumped when tiles came, changed or went, and when a distro's settings changed. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    /** Questions answered or put off, and until when they don't come up by themselves. */
    private val putOff = ConcurrentHashMap<String, Long>()

    /** The distro whose home is in front, for its questions. */
    @Volatile
    private var home: Pair<Context, String>? = null

    /** What the worker knows about a distro with sync on. */
    private class Slot(val id: String, var config: SyncConfig) {
        var stamp: String? = null
        var source: Inventory.Source? = null
        var inventory: Pair<String, Inventory>? = null
        val watches = HashMap<File, Watch>()
        var last: SyncPass.Result? = null
        /** Of the last look that could see the packages. */
        var jobs: List<AppSync.Job> = emptyList()
        var toldPaused: SyncStatus.Paused? = null
    }

    private class Watch(val inode: Long, val observer: FileObserver)

    private val slots = LinkedHashMap<String, Slot>()
    val catalog: List<CatalogApp> by lazy { AppCatalog.load(app) }

    fun init(context: Context) {
        app = context.applicationContext
        store = InstallationStore(app)
        launcher = LauncherStore(app)
        folders = FolderStore(store)
        passphrase = Passphrase.Store(app)
        lockPassword = LockPassword(app)
        installs = SyncInstalls(app, store, { catalog }, ::change, ::kick) { _changes.update { it + 1 } }
        work { reload() }
    }

    private fun work(block: () -> Unit) {
        worker.execute {
            try {
                block()
            } catch (t: Throwable) {
                Log.w(TAG, "sync failed", t)
            }
        }
    }

    private fun files(id: String) = SyncFiles(File(store.installationDir(id), "sync"))

    fun config(id: String): SyncConfig? = files(id).config()

    /** Reads which distros sync, and listens while any does. */
    private fun reload() {
        val configs = store.list().mapNotNull { i -> files(i.id).config()?.takeIf { it.on && it.folder != null }?.let { i.id to it } }.toMap()
        for (gone in slots.keys - configs.keys) slots.remove(gone)?.let(::drop)
        for ((id, c) in configs) slots.getOrPut(id) { Slot(id, c) }.let {
            if (it.config != c) it.stamp = null
            it.config = c
        }
        on = slots.isNotEmpty()
        listen(on)
        kick(0)
    }

    private fun drop(slot: Slot) {
        slot.watches.values.forEach { it.observer.stopWatching() }
        installs.end(slot.id)
        _status.update { it - slot.id }
        SyncAlerts.clear(app, slot.id)
    }

    private fun listen(yes: Boolean) {
        if (yes == (listening != null)) return
        val cm = app.getSystemService(ConnectivityManager::class.java)
        if (!yes) {
            listening?.cancel()
            listening = null
            networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            networkCallback = null
            return
        }
        listening = scope.launch {
            launch { LauncherStore.writes.drop(1).collect { kick() } }
            launch { FolderStore.changed.drop(1).collect { kick() } }
            launch { ZeroTier.state.map { s -> s.networks to (s.inTunnel to s.wifiOff.keys) }.distinctUntilChanged().drop(1).collect { kick() } }
            // A program that ended may have been in the way.
            launch { SessionHolds.reasons.map { it.size }.distinctUntilChanged().drop(1).collect { if (waits()) kick(2_000) } }
        }
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (waits()) kick(2_000)
            }
        }
        runCatching { cm.registerNetworkCallback(request, callback) }.onSuccess { networkCallback = callback }
    }

    private fun waits() = _status.value.values.any { it.jobs.isNotEmpty() || it.networksWait || it.foldersWait }

    /** Looks at every distro with sync on, after [delayMs]; several calls are one look. */
    fun kick(delayMs: Long = 1_000) {
        if (!on) return
        synchronized(worker) {
            val n = next
            if (n != null && !n.isDone && n.getDelay(TimeUnit.MILLISECONDS) <= delayMs) return
            n?.cancel(false)
            next = worker.schedule({
                synchronized(worker) { next = null }
                try {
                    lookAtAll()
                } catch (t: Throwable) {
                    Log.w(TAG, "sync failed", t)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun lookAtAll() {
        for (slot in slots.values.toList()) {
            try {
                look(slot)
            } catch (e: IOException) {
                Log.w(TAG, "sync of ${slot.id}: $e")
                pause(slot, SyncStatus.Paused.NOT_WRITABLE)
            } catch (t: Throwable) {
                Log.w(TAG, "sync of ${slot.id} failed", t)
            }
        }
    }

    // --- One distro ----------------------------------------------------------

    private class At(val dir: File?, val paused: SyncStatus.Paused?)

    /** Where [folder] is on the host, or why it can't be used. */
    private fun locate(folder: GuestFolder): At {
        val inst = store.load(folder.distro)?.takeIf { it.state == Installation.State.READY }
            ?: return At(null, SyncStatus.Paused.NO_DISTRO)
        val place = GuestPaths.resolve(store.rootfsDir(inst.id), inst.externalBinds, folder.path)
            ?: return At(null, SyncStatus.Paused.NO_FOLDER)
        place.bind?.let {
            if (it.readOnly) return At(null, SyncStatus.Paused.READ_ONLY)
            if (AllFilesAccess.requiresGrant(it.hostPath) && !AllFilesAccess.granted()) return At(null, SyncStatus.Paused.NO_ACCESS)
        }
        // Never made here: an empty stand-in for a folder that is gone would sync nothing.
        return if (place.dir.isDirectory) At(place.dir, null) else At(null, SyncStatus.Paused.NO_FOLDER)
    }

    private fun pause(slot: Slot, why: SyncStatus.Paused) {
        slot.stamp = null
        _status.update { it + (slot.id to SyncStatus(paused = why, lookedAt = System.currentTimeMillis())) }
        if (slot.toldPaused == why) return
        slot.toldPaused = why
        store.load(slot.id)?.let { SyncAlerts.paused(app, it, why) }
        if (why == SyncStatus.Paused.NO_PASSPHRASE) askPassphrase()
    }

    private fun look(slot: Slot) {
        val id = slot.id
        val inst = store.load(id)
        // Its settings go with it: a new distro of the same name starts without.
        if (inst == null || files(id).config()?.on != true) {
            slots.remove(id)?.let(::drop)
            on = slots.isNotEmpty()
            return
        }
        val distro = DistroRegistry.forInstallation(inst)
        if (inst.state != Installation.State.READY || distro == null) return
        val folder = slot.config.folder ?: return
        val typed = passphrase.load() ?: return pause(slot, SyncStatus.Paused.NO_PASSPHRASE)
        // An export copies what is there.
        if (DistroBusy.isBusy(id) || DistroBusy.isBusy(folder.distro)) return kick(60_000)
        val at = locate(folder)
        val picked = at.dir ?: return pause(slot, at.paused!!)
        val share = File(picked, slot.config.share)
        if (slot.toldPaused != null) {
            slot.toldPaused = null
            SyncAlerts.clearPaused(app, id)
        }
        val source = slot.source ?: distro.appFamily?.let { family ->
            Inventory.Source(store.rootfsDir(id), distro.key, family, distro.basePackages, catalog, scripts(family)).also { slot.source = it }
        }
        watch(slot, picked, share, source)

        val networks = linked(id)
        val stamp = stamp(slot, inst, share, source, networks)
        val last = slot.last
        val result = if (last != null && stamp == slot.stamp) last else {
            val r = pass(slot, inst, distro, share, source, networks, typed).run()
            slot.last = r
            // As it was before: what the pass itself wrote is looked at again.
            slot.stamp = stamp.takeIf { r.apps != null || source == null }
            r.tiles?.let { tilesChanged(inst, it) }
            if (r.settings?.changed == true) settingsChanged()
            r
        }
        var state = result.state
        var networksWait = false
        val wanted = result.networks
        if (wanted != null) {
            if (applyNetworks(inst, state, wanted)) {
                state = files(id).state(launcher.file(id)) ?: state
                slot.stamp = null
                kick(0)
            } else {
                networksWait = true
            }
        }
        val foldersWait = result.folders?.wanted != null && !applyFolders(inst, slot, result.folders)
        result.apps?.let { slot.jobs = it.jobs }
        val jobs = slot.jobs
        val seen = when {
            jobs.isEmpty() -> SyncInstalls.Look(emptyMap(), null)
            // apt or pacman is at work, sync's own or the user's.
            result.apps == null -> SyncInstalls.Look(
                jobs.associate { it.key to if (installs.isRunning(id)) SyncHold.NOW else SyncHold.BUSY }, null,
            )
            else -> installs.look(SyncInstalls.Work(inst, distro, slot.config, state, jobs, networksWait))
        }
        _status.update {
            it + (id to SyncStatus(
                devices = result.devices, tooNew = result.tooNew, jobs = jobs, holds = seen.holds,
                networksWait = networksWait, foldersWait = foldersWait, question = seen.question,
                passphrase = when {
                    (result.shut - typed.replaces).isNotEmpty() || result.passwords?.state == PasswordSync.State.OTHER_PASSPHRASE -> SyncStatus.Shared.NO
                    result.shut.isNotEmpty() -> SyncStatus.Shared.NOT_YET
                    else -> SyncStatus.Shared.YES
                },
                passwordsWait = result.passwords?.waiting.orEmpty(),
                lookedAt = System.currentTimeMillis(),
            ))
        }
        ask(inst, seen.question)
    }

    private fun linked(id: String): List<ZtNetwork>? =
        if (!ZeroTier.listKnown || ZeroTier.isOnScreen) null else ZeroTier.networksFor(id)

    private fun pass(
        slot: Slot, inst: Installation, distro: Distro, share: File, source: Inventory.Source?, networks: List<ZtNetwork>?,
        typed: Passphrase,
    ) = SyncPass(
        inst.id, slot.config, files(inst.id), SyncFolder(share, slot.config.device, typed), launcher,
        deviceName = "${deviceName()} (${DistroRegistry.displayLabel(inst)})",
        distro = distro.key, now = System.currentTimeMillis(), networks = networks,
        folders = folders,
        settings = { change ->
            store.update(inst.id) { i ->
                if (i.state != Installation.State.READY) return@update null
                val here = DistroSettings.of(i)
                change(here, store.metadataFile(i.id).lastModified()).takeIf { it != here }?.into(i)
            }
        },
        passphrase = typed,
        lock = { theirs -> lockPassword.newest(theirs) { !DistroLock.hasScreenLock(app) } },
        inventory = { known, logs -> source?.let { inventory(slot, inst, it, known, logs) } },
    )

    fun deviceName(): String =
        Global.getString(app.contentResolver, "device_name")?.trim()?.ifEmpty { null } ?: Build.MODEL

    private fun scripts(family: String): List<String> = catalog.filter { family in it.scripts }.map { a ->
        runCatching { app.assets.open("${AppCatalog.ASSET_DIR}/${a.id}/$family.sh").use { it.readBytes().decodeToString() } }.getOrDefault("")
    }

    /** Changes when a look could find something new. */
    private fun stamp(slot: Slot, inst: Installation, share: File, source: Inventory.Source?, networks: List<ZtNetwork>?): String {
        fun of(f: File) = "${f.name} ${f.lastModified()} ${f.length()}"
        val sb = StringBuilder()
        share.listFiles().orEmpty().filter { !it.name.startsWith(".") }.sortedBy { it.name }.forEach { sb.append(of(it)).append('\n') }
        sb.append(of(launcher.file(slot.id))).append('\n').append(networks?.hashCode()).append('\n')
        sb.append(DistroSettings.of(inst)).append(folders.load(slot.id)).append('\n')
        sb.append(of(launcher.passwords(slot.id).file)).append(' ').append(passphrase.stamp).append(' ').append(lockPassword.stamp).append('\n')
        // After Exit or a run something else may hold, without a file changing.
        if (source != null) sb.append(packagesStamp(source))
        return sb.toString()
    }

    private fun packageFiles(source: Inventory.Source): List<File> {
        val names = if (source.family == "arch") listOf("var/lib/pacman/local", "etc/pacman.conf", "etc/pacman.d", "etc/pacman.d/gnupg/pubring.gpg")
        else listOf("var/lib/dpkg/status", "var/lib/dpkg/updates", "var/lib/apt/extended_states", "etc/apt/sources.list.d", "etc/apt/sources.list")
        return (names + source.log + Inventory.APPS_LOG).map { AppUninstall.readable(File(source.rootfs, it)) }
    }

    private fun packagesStamp(source: Inventory.Source): String {
        val sources = File(source.rootfs, "etc/apt/sources.list.d").listFiles().orEmpty().sortedBy { it.name }
        return (packageFiles(source) + sources).joinToString("\n") { "${it.name} ${it.lastModified()} ${it.length()}" }
    }

    private fun inventory(
        slot: Slot, inst: Installation, source: Inventory.Source, known: Set<String>, logs: Map<String, String>,
    ): Inventory? {
        if (installs.isRunning(inst.id)) return null
        val stamp = packagesStamp(source) + Json.hash(known.sorted().toString()) + logs.hashCode()
        slot.inventory?.takeIf { it.first == stamp }?.let { return it.second }
        val running = runCatching { ProcessScanner.scan(app, listOf(inst)).processes.any { it.comm in PACKAGE_MANAGERS } }.getOrDefault(false)
        if (running) {
            kick(10_000)
            return null
        }
        val keys = if (source.repos.hasPacmanRepos) pacmanKeys(inst, source) ?: return null else null
        val inv = Inventory.read(source, known, logs, keys) ?: run {
            kick(60_000)
            return null
        }
        // With the logs read to their end it says the same again, and nothing about removals.
        slot.inventory = (packagesStamp(source) + Json.hash(known.sorted().toString()) + inv.logs.hashCode()) to inv.settled()
        return inv
    }

    private val pacmanKeyCache = HashMap<String, Pair<String, String>>()

    /** The repository keys the user gave pacman; null when the distro can't be entered now. */
    private fun pacmanKeys(inst: Installation, source: Inventory.Source): String? {
        val ring = File(source.rootfs, "etc/pacman.d/gnupg/pubring.gpg")
        val stamp = "${ring.lastModified()} ${ring.length()}"
        pacmanKeyCache[inst.id]?.takeIf { it.first == stamp }?.let { return it.second }
        if (onMain { DistroLock.allows(app, inst) } != true && !DistroLock.hasPrograms(app, inst)) return null
        return runCatching {
            AppCatalog.syncGuestFiles(app)
            val proc = TawcrootMethod(app).startInside(source.rootfs.path, "exec bash ${AppCatalog.GUEST_DIR}/sync.sh arch keys </dev/null 2>/dev/null", null)
            val pid = MethodRunHelper.pidOf(proc)
            GuestServices.add(pid)
            try {
                MethodRunHelper.collectProcess(proc, onLine = null).takeIf { it.ok }?.output
            } finally {
                GuestServices.remove(pid)
            }
        }.getOrNull()?.also { pacmanKeyCache[inst.id] = stamp to it }
    }

    private fun tilesChanged(inst: Installation, r: TileSync.Result) {
        if (r.removed.isEmpty() && r.touched.isEmpty()) return
        _changes.update { it + 1 }
        // Android's home screen: only what is pinned there already.
        for ((entry, name) in r.removed) {
            runCatching { EntryShortcuts.disablePin(app, inst.id, entry, app.getString(R.string.sync_pin_removed, name)) }
        }
        for (entry in r.touched) runCatching { WebApps.refreshPin(app, inst, entry) }
    }

    /** After a change of the user's, see [me.phie.tawc.levels.Levels]. */
    private fun settingsChanged() {
        _changes.update { it + 1 }
        AppPower.settingsChanged()
        WindowScale.changes.update { it + 1 }
    }

    // --- Networks ------------------------------------------------------------

    /** Gives [inst] the networks [wanted], unless something runs that uses what changes; then false. */
    private fun applyNetworks(inst: Installation, state: SyncState, wanted: List<ZtNetwork>): Boolean {
        val item = state.items[SyncKey.ZEROTIER] ?: return true
        val current = ZeroTier.state.value.networks
        val plan = ZtSync.plan(current, inst.id, wanted)
        val involved = store.list().filter { it.id in plan.distros }
        if (involved.isNotEmpty() && ProcessScanner.busyInstalls(app, involved).isNotEmpty()) return false
        if (involved.any { installs.isRunning(it.id) }) return false
        val done = onMain {
            // The user may have been faster.
            if (ZeroTier.state.value.networks != current || ZeroTier.isOnScreen) return@onMain false
            if (plan.next != current) ZeroTier.applySynced(plan.next, plan.removed)
            true
        }
        if (done != true) return false
        val now = ZeroTier.networksFor(inst.id)
        change(inst.id) { it.copy(applied = it.applied + (SyncKey.ZEROTIER to ZtSync.appliedNow(now, item))) }
        if (plan.endsRouteAll) SyncAlerts.routeEnded(app, inst) else if (now.any { it.routeAll }) SyncAlerts.clearRouteEnded(app, inst.id)
        return true
    }

    // --- Remote folders --------------------------------------------------------

    /** Gives [inst] the folders that [r] wants, unless something runs there that would go on with the old ones; then false. */
    private fun applyFolders(inst: Installation, slot: Slot, r: FolderSync.Result): Boolean {
        val wanted = r.wanted ?: return true
        val now = folders.load(inst.id)
        val gone = now.filter { f -> wanted.none { it.id == f.id } }
        val moves = gone.isNotEmpty() || wanted.any { w -> !w.sameBind(now.firstOrNull { it.id == w.id }) }
        if (moves) {
            if (installs.isRunning(inst.id) || ProcessScanner.busyInstalls(app, listOf(inst)).isNotEmpty()) return false
            if (Folders.isMounted(inst.id)) {
                // Ejected by itself in a minute.
                kick(70_000)
                return false
            }
            // Programs it starts would have the old ones.
            SessionBus.forget(inst.id)?.get()
        }
        slot.stamp = null
        folders.update(inst.id) { wanted }
        for (f in gone) Folders.removed(inst.id, f)
        change(inst.id) { s -> s.copy(applied = s.applied.filterKeys { !FolderSync.handles(it) } + r.then) }
        return true
    }

    // --- Files that change -----------------------------------------------------

    private fun watch(slot: Slot, picked: File, share: File, source: Inventory.Source?) {
        fun sync(name: String?) = name?.startsWith(".") != true
        val wanted = LinkedHashMap<File, (String?) -> Boolean>()
        wanted[picked] = { it == null || it == slot.config.share }
        wanted[share] = ::sync
        wanted[File(share, "icons")] = ::sync
        if (source != null) {
            val rootfs = source.rootfs
            if (source.family == "arch") {
                wanted[File(rootfs, "etc")] = { it == "pacman.conf" }
                wanted[File(rootfs, "var/log")] = { it == "pacman.log" || it == "tawc-apps.log" }
            } else {
                wanted[File(rootfs, "etc/apt/sources.list.d")] = { it?.endsWith(".list") == true || it?.endsWith(".sources") == true }
                wanted[File(rootfs, "var/log/apt")] = { it == "history.log" }
                wanted[File(rootfs, "var/log")] = { it == "tawc-apps.log" }
            }
        }
        for (gone in slot.watches.keys - wanted.keys) slot.watches.remove(gone)?.observer?.stopWatching()
        for ((dir, matters) in wanted) {
            val inode = runCatching { Os.stat(dir.path).st_ino }.getOrNull()
            val old = slot.watches[dir]
            if (old != null && old.inode == inode) continue
            old?.observer?.stopWatching()
            slot.watches.remove(dir)
            if (inode == null) continue
            val observer = object : FileObserver(dir, WATCHED) {
                override fun onEvent(event: Int, path: String?) {
                    val gone = event and (DELETE_SELF or MOVE_SELF) != 0
                    // Without a name also when Android stops watching.
                    if (gone || path != null && matters(path)) kick(1_500)
                }
            }
            observer.startWatching()
            slot.watches[dir] = Watch(inode, observer)
        }
    }

    // --- From the rest of TAWC -------------------------------------------------

    fun onScreenResumed() = kick(500)

    /** [id]'s home is in front: installs may start, and its questions show there. */
    fun homeShown(activity: Context, id: String) {
        if (!on) return
        home = activity to id
        opened(id)
        if (_status.value.values.any { it.paused == SyncStatus.Paused.NO_PASSPHRASE }) askPassphrase()
        // Shown again on every return, unless put off.
        _status.value[id]?.question?.let { showOnHome(it) }
    }

    fun homeHidden() {
        home = null
    }

    /** An app of [id] was started. */
    fun opened(id: String) {
        if (!on) return
        work {
            if (id !in slots) return@work
            installs.opened(id)
            kick(0)
        }
        if (ZeroTier.networksFor(id).any { it.waiting }) main.post { ZeroTier.probe() }
    }

    // --- The passphrase ----------------------------------------------------------

    enum class Typed { OK, OTHER, FAILED }

    /** [id] syncs, and no passphrase was typed on this device. Blocking. */
    fun needsPassphrase(id: String): Boolean = config(id)?.let { it.on && it.folder != null } == true && passphrase.load() == null

    /** Blocking. */
    fun hasPassphrase(): Boolean = passphrase.load() != null

    @Volatile
    private var askedPassphrase = false

    /** Once on the home of a distro: sync that was set up before 1.75 needs one now. */
    private fun askPassphrase() {
        main.post {
            val activity = home?.first as? AppCompatActivity ?: return@post
            if (askedPassphrase || activity.isFinishing || activity.isDestroyed) return@post
            askedPassphrase = true
            PassphraseDialog.show(activity)
        }
    }

    /**
     * Uses [text] for all distros, and brings them up to date.
     * [Typed.OTHER] and nothing changed when another device has a different
     * one in a share, also in that of [next], which is to be synced; unless
     * this is to [replace] that. Answers on the main thread.
     */
    fun setPassphrase(text: String, replace: Boolean, next: SyncConfig? = null, answer: (Typed) -> Unit) = work {
        val typed = try {
            val new = passphrase.load()?.copy(text = text, replaces = emptySet()) ?: Passphrase(text)
            val fits = (slots.values.map { it.config to files(it.id).state(launcher.file(it.id)) } + listOfNotNull(next?.to(null))).map { (c, state) ->
                val dir = c.folder?.let(::locate)?.dir
                Passphrase.fit(text, dir?.let { SyncFolder(File(it, c.share), c.device, new).read() }, state, c.device)
            }
            if (fits.any { it.others.isNotEmpty() } && !replace) Typed.OTHER else {
                passphrase.save(new.copy(replaces = fits.flatMap { it.replaces }.toSet()))
                lookAtAll()
                Typed.OK
            }
        } catch (t: Throwable) {
            Log.w(TAG, "sync: passphrase: ${t.javaClass.simpleName}")
            Typed.FAILED
        }
        main.post { answer(typed) }
    }

    fun onExit() {
        if (on) installs.onExit()
    }

    /** Exit of just [distroId]. */
    fun onExit(distroId: String) {
        if (on) installs.onExit(distroId)
    }

    // --- Questions -------------------------------------------------------------

    private fun ask(inst: Installation, q: SyncQuestion?) {
        if (q == null || isPutOff(inst.id, q)) return SyncAlerts.clearQuestion(app, inst.id)
        if (SyncAskActivity.isUp(inst.id)) return
        if (home?.second == inst.id) return showOnHome(q)
        // Only its home asks about connecting: nothing waits for the answer elsewhere.
        if (q !is SyncQuestion.Network) SyncAlerts.question(app, inst, q)
    }

    private fun showOnHome(q: SyncQuestion) {
        main.post {
            val (activity, id) = home ?: return@post
            if (isPutOff(id, q)) return@post
            SyncAskActivity.show(activity, id)
            SyncAlerts.clearQuestion(app, id)
        }
    }

    private fun isPutOff(id: String, q: SyncQuestion) = (putOff["$id ${q.id}"] ?: 0) > System.currentTimeMillis()

    /** Asked again when the distro is opened some hours later; its sync screen shows it all along. */
    fun later(id: String, q: SyncQuestion) {
        putOff["$id ${q.id}"] = System.currentTimeMillis() + LATER_MS
        SyncAlerts.clearQuestion(app, id)
    }

    /** [q]: what was answered; it isn't asked again while the answer is worked in. */
    private fun answer(id: String, q: SyncQuestion? = null, block: () -> Unit) {
        q?.let { later(id, it) }
        work { answered(id, block) }
    }

    private fun answered(id: String, block: () -> Unit) {
        block()
        SyncAlerts.clearQuestion(app, id)
        slots[id]?.stamp = null
        kick(0)
    }

    fun go(id: String, q: SyncQuestion.Go, keys: Set<String>) = answer(id, q) { installs.go(id, q, keys) }
    fun overMobile(id: String, q: SyncQuestion.Mobile) = answer(id, q) { installs.mobile(id, q.jobs) }
    fun direct(id: String, q: SyncQuestion.Network) = answer(id, q) { installs.direct(id, q.jobs) }
    fun along(id: String, q: SyncQuestion.Along, yes: Boolean) = answer(id, q) { installs.along(id, q, yes) }
    fun skip(id: String, job: AppSync.Job) = answer(id) { installs.skip(id, job) }
    fun retry(id: String, job: AppSync.Job) = answer(id) { installs.retry(id, job) }

    // --- Settings --------------------------------------------------------------

    /** What the first sync with a folder would do, by name. */
    class Preview(
        val tiles: List<String>,
        /** Here and there already, but not the same: here it becomes as there. */
        val changed: List<String>,
        val apps: List<String>,
        val networks: List<String>,
        /** The distro's battery settings change here. */
        val settings: Boolean,
        /** From here, for the others. */
        val sent: List<String>,
        val devices: List<String>,
        val paused: SyncStatus.Paused?,
        /** Something couldn't be looked at just now. */
        val partly: Boolean,
        /** What another device has there can't be read with the passphrase of this one. */
        val otherPassphrase: Boolean = false,
    )

    /** Blocking; not on the main thread. */
    fun preview(id: String, config: SyncConfig): Preview? = worker.submit(Callable {
        val inst = store.load(id) ?: return@Callable null
        val distro = DistroRegistry.forInstallation(inst) ?: return@Callable null
        val at = locate(config.folder ?: return@Callable null)
        val typed = passphrase.load()
        val paused = at.paused ?: SyncStatus.Paused.NO_PASSPHRASE.takeIf { typed == null }
        if (paused != null) return@Callable Preview(emptyList(), emptyList(), emptyList(), emptyList(), false, emptyList(), emptyList(), paused, false)
        val source = distro.appFamily?.let { Inventory.Source(store.rootfsDir(id), distro.key, it, distro.basePackages, catalog, scripts(it)) }
        val networks = linked(id)
        val r = pass(Slot(id, config), inst, distro, File(at.dir!!, config.share), source, networks, typed!!).run(dry = true)
        val have = networks.orEmpty().map { it.id }.toSet()
        val jobs = r.apps?.jobs.orEmpty()
        // A changed tile without a name of its own is known by its id only.
        val scanned by lazy { runCatching { LauncherEntry.scan(store.rootfsDir(id).path) }.getOrDefault(emptyList()).associate { it.id to it.name } }
        fun named(tiles: List<String>?) = tiles.orEmpty().map { scanned[it] ?: it }.sorted()
        fun groups(names: List<String>?) = names.orEmpty().map { app.getString(R.string.sync_name_group, it) }.sorted()
        val sentApps = r.apps?.sent.orEmpty().map { k -> AppSync.Job(k, r.state.items.getValue(k), null) }
        Preview(
            tiles = named(r.tiles?.added) + groups(r.groups?.added) + r.folders?.added.orEmpty(),
            changed = named(r.tiles?.changed),
            apps = jobs.map { SyncNames.of(app, it, catalog) }.sortedBy { it.lowercase() },
            networks = r.networks.orEmpty().filter { it.id !in have }.map { it.label },
            settings = r.settings?.changed == true,
            sent = named(r.tiles?.sent) + groups(r.groups?.sent) + r.folders?.sent.orEmpty() + sentApps.map { SyncNames.of(app, it, catalog) }.sortedBy { it.lowercase() } +
                (if (r.networksSent) networks.orEmpty().map { it.label } else emptyList()) +
                listOfNotNull(app.getString(R.string.sync_name_settings).takeIf { r.settings?.sent == true }),
            devices = r.devices,
            paused = null,
            partly = r.apps == null && source != null || r.tiles == null || r.settings == null || networks == null,
            otherPassphrase = (r.shut - typed.replaces).isNotEmpty(),
        )
    }).get()

    /** Shares in [folder], to choose from. Blocking. */
    fun sharesIn(folder: GuestFolder): List<String> = locate(folder).dir?.let(SyncFolder::shares).orEmpty()

    /** Whether [folder] can be used, else why not. Blocking. */
    fun check(folder: GuestFolder): SyncStatus.Paused? = locate(folder).paused

    /** The folder another distro on this device uses already. Blocking. */
    fun knownFolder(): GuestFolder? = store.list().firstNotNullOfOrNull { i -> files(i.id).config()?.takeIf { it.on }?.folder }

    /** Saves [config]; with sync off, what it knew goes, and the next time is a first time again. */
    fun save(id: String, config: SyncConfig, done: () -> Unit = {}) = work {
        val f = files(id)
        f.save(config)
        if (!config.on) f.forget()
        slots[id]?.let {
            it.last = null
            it.jobs = emptyList()
        }
        reload()
        main.post(done)
    }

    /** Changes [id]'s state on the worker and waits for it. */
    private fun change(id: String, edit: (SyncState) -> SyncState) {
        fun now() {
            val f = files(id)
            val s = f.state(launcher.file(id)) ?: return
            f.save(edit(s))
            slots[id]?.stamp = null
        }
        if (Thread.currentThread() === thread) now() else worker.submit(::now).get()
    }

    private fun <T> onMain(block: () -> T): T? {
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
}
