package me.phie.tawc.folders

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.RootShell
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.session.DistroClose
import me.phie.tawc.session.Hold
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.zerotier.ZeroTier
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Mounts and ejects remote folders (notes/remote-folders.md). One is mounted
 * from a tap in Files or in TAWC, or with the first program of its distro
 * ([FolderGate]), and ejected from there, by Exit, or once nothing of the
 * distro runs any more.
 */
internal object Folders {
    private const val TAG = "tawc"
    /** Nothing of the distro runs for this long: its folders go too. */
    private const val IDLE_MS = 60_000L
    /** Without any progress, when the distro is closed: the rest goes with the next mount. */
    const val CLOSE_WAIT_MS = 20_000L
    /** In all. */
    private const val CLOSE_MOST_MS = 60_000L
    private const val EJECT_WAIT_MS = 30_000L
    private const val QUICK_MS = 1_000L
    private const val LOOK_MS = 1_000L
    /** Networks come and go in bursts. */
    private const val SETTLE_MS = 700L

    enum class Phase { OFF, MOUNTING, MOUNTED, EJECTING }

    /** [error]: why the last mount failed. */
    data class State(val phase: Phase = Phase.OFF, val error: String? = null)

    private class Mount(val installId: String, val folder: RemoteFolder, val tree: FolderTree, val link: FolderLink, val disk: NativeFolderDisk) {
        @Volatile var hold: Hold? = null
    }

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mounts = ConcurrentHashMap<String, Mount>()
    private val state = MutableStateFlow<Map<String, State>>(emptyMap())

    private val left = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Files still on their way from distros that are being closed. */
    val uploading: StateFlow<Map<String, Int>> get() = left

    /** By [FolderServer.key]; what isn't in it is [Phase.OFF]. */
    val states: StateFlow<Map<String, State>> get() = state

    fun stateOf(installId: String, folder: String): State = state.value[FolderServer.key(installId, folder)] ?: State()

    fun isMounted(installId: String): Boolean = mounts.values.any { it.installId == installId }

    val isAnyMounted: Boolean get() = mounts.isNotEmpty()

    fun init(context: Context) {
        app = context.applicationContext
        scope.launch { followNetwork() }
        scope.launch {
            combine(SessionHolds.reasons, state) { _, s -> DistroClose.inUse() to s.filterValues { it.phase == Phase.MOUNTED }.keys }.distinctUntilChanged().collectLatest { (used, _) ->
                while (mounts.values.any { it.installId !in used } || FolderGate.anyDoneBesides(used)) {
                    delay(IDLE_MS)
                    ejectIdle()
                }
            }
        }
    }

    /** Folders of distros where nothing runs any more. */
    private fun ejectIdle() {
        val used = DistroClose.inUse()
        val store = InstallationStore(app)
        for (id in (mounts.values.map { it.installId } + FolderGate.done()).distinct()) {
            if (id in used) continue
            val inst = store.load(id)
            if (inst != null && DistroLock.hasPrograms(app, inst)) continue
            for (m in mounts.values.filter { it.installId == id }) ejectNow(m, anyway = false, EJECT_WAIT_MS)
            FolderGate.ended(id)
        }
    }

    // ---- mounting ----

    /** Connects and mounts it; programs that go there meanwhile wait. [done] gets what went wrong, or null. Async. */
    fun mount(installId: String, folder: RemoteFolder, done: (String?) -> Unit = {}) {
        val key = FolderServer.key(installId, folder.id)
        val m = synchronized(this) {
            when (stateOf(installId, folder.id).phase) {
                Phase.MOUNTED -> null
                Phase.MOUNTING, Phase.EJECTING -> {
                    thread(name = "folder-wait", isDaemon = true) { done(settled(key)) }
                    return
                }
                Phase.OFF -> try {
                    create(installId, folder).also {
                        // At once: a program that starts now waits for it.
                        FolderServer.add(key, it.tree)
                        mounts[key] = it
                        set(key, State(Phase.MOUNTING))
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "folders: $t")
                    set(key, State(error = textOf(t)))
                    return done(textOf(t))
                }
            }
        } ?: return done(null)
        thread(name = "folder-mount", isDaemon = true) {
            val wrong = try {
                m.hold = SessionHolds.acquire(Reason.Folders(installId))
                m.tree.start()
                null
            } catch (t: Throwable) {
                Log.w(TAG, "folders: mounting failed: ${t.message}")
                textOf(m.failure ?: t)
            }
            // It may have been ejected meanwhile.
            val over = synchronized(this) { (mounts[key] !== m || state.value[key]?.phase != Phase.MOUNTING).also { if (!it && wrong == null) set(key, State(Phase.MOUNTED)) } }
            if (wrong != null) drop(key, m, State(error = wrong))
            done(wrong ?: if (over) app.getString(R.string.folders_ejected) else null)
        }
    }

    /** [mount] for a tap: asks who it is first, unless it is on its way already. [done] gets "" if they don't say. Main thread. */
    fun mountAsking(context: Context, installId: String, folder: RemoteFolder, done: (String?) -> Unit) {
        when (stateOf(installId, folder.id).phase) {
            Phase.MOUNTED, Phase.MOUNTING -> mount(installId, folder, done)
            Phase.EJECTING -> done(app.getString(R.string.folders_ejecting))
            Phase.OFF -> if (!hasTile(installId, folder)) done(app.getString(R.string.folders_no_tile)) else {
                FolderAsk.unlock(context, app.getString(R.string.folders_unlock, folder.name)) { ok ->
                    if (ok) mount(installId, folder, done) else done("")
                }
            }
        }
    }

    /** Without its SSH tile there is nothing to ask for. Reads a file. */
    fun hasTile(installId: String, folder: RemoteFolder): Boolean = LauncherStore(app).load(installId)?.fields(folder.tile)?.ssh != null

    /** What to tell about an eject that came to [r]; null: nothing. */
    fun textOf(context: Context, installId: String, folder: String, r: FolderTree.Ejected): String? = when (r) {
        FolderTree.Ejected.DONE -> null
        FolderTree.Ejected.IN_USE -> context.getString(R.string.folders_in_use)
        FolderTree.Ejected.UNSENT -> unsent(installId, folder).files.coerceAtLeast(1).let { context.resources.getQuantityString(R.plurals.folders_unsent_eject, it, it) }
    }

    /** What the attempt itself said, which tells more than the error number it led to. */
    private val Mount.failure: Throwable? get() = tree.connectError

    private fun settled(key: String): String? {
        while (true) {
            val s = state.value[key] ?: State()
            if (s.phase == Phase.MOUNTED) return null
            if (s.phase == Phase.OFF) return s.error ?: app.getString(R.string.folders_ejected)
            Thread.sleep(50)
        }
    }

    private fun create(installId: String, folder: RemoteFolder): Mount {
        val store = FolderStore(app)
        store.tree(installId, folder.id)
        val base = asTheKernelSays(store.base(installId, folder.id))
        val key = FolderServer.key(installId, folder.id)
        lateinit var tree: FolderTree
        val disk = NativeFolderDisk(base.path) { watch, name -> tree.closed(watch, name) }
        val link = FolderLink(app, installId, folder.tile, folder.name)
        val target = link.target(folder.path)
        fun line(name: String) = FolderLine(name, SystemClock::elapsedRealtime, { Log.i(TAG, "folders: $key: $it") }, link::connect)
        tree = FolderTree(
            base, bytes(folder.path), folder.readOnly, disk, line("main"), line("bulk"),
            ProxyStreams(app.getSystemService(StorageManager::class.java)),
            FolderTree.Settings(
                OsConstants.O_NOFOLLOW, SystemClock::elapsedRealtime, log = { Log.i(TAG, "folders: $key: $it") },
                failed = { name, errno -> say(app.getString(R.string.folders_file_failed, text(name), folder.name, app.getString(why(errno)))) },
                conflict = { name, now -> say(app.getString(R.string.folders_conflict, text(name), folder.name, text(now))) },
                visible = { DistroLock.foregroundTracker.isInFront }, device = device(),
                target = target, elsewhere = { files, before -> link.elsewhere(files, before, target) },
            ),
        )
        return Mount(installId, folder, tree, link, disk)
    }

    /** Why the other machine didn't take a file, for a sentence. */
    fun why(errno: Int): Int = when (errno) {
        Errno.EACCES -> R.string.folders_why_access
        Errno.EROFS -> R.string.folders_why_read_only
        else -> R.string.folders_why_refused
    }

    fun say(text: String) = Handler(Looper.getMainLooper()).post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }

    /** Names are bytes; the user typed text. */
    private fun bytes(path: String) = String(path.trim().toByteArray(), Charsets.ISO_8859_1)
    private fun text(name: String) = String(name.toByteArray(Charsets.ISO_8859_1))

    /** Android has more than one name for its data folders, and tawcroot compares this with what the kernel calls its binds. */
    private fun asTheKernelSays(f: File): File =
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { File(Os.readlink("/proc/self/fd/${it.fd}")) }

    private fun device(): String {
        val f = File(app.filesDir, "folders-device")
        runCatching { f.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        return RemoteFolder.newId().also { runCatching { f.writeText(it) } }
    }

    private fun textOf(t: Throwable): String = when {
        t is Failure -> when (t.errno) {
            Errno.ENOENT -> app.getString(R.string.folders_missing)
            Errno.ENOTDIR -> app.getString(R.string.folders_not_a_folder)
            Errno.EACCES -> app.getString(R.string.folders_no_access)
            Errno.ENOTCONN -> app.getString(R.string.folders_ejected)
            Errno.ECANCELED -> app.getString(R.string.folders_declined)
            else -> app.getString(R.string.folders_no_answer)
        }
        else -> t.message?.ifBlank { null } ?: app.getString(R.string.folders_no_answer)
    }

    private fun set(key: String, s: State) = state.update { if (s == State()) it - key else it + (key to s) }

    private fun drop(key: String, m: Mount, s: State) {
        // Once.
        if (!mounts.remove(key, m)) return
        m.tree.stop()
        m.link.stop()
        m.disk.close()
        FolderServer.remove(key, m.tree)
        if (mounts.values.none { it.installId == m.installId && it.folder.tile == m.folder.tile }) m.link.forget()
        set(key, s)
        m.hold?.release()
    }

    // ---- ejecting ----

    /** Uploads what is left, then deletes the local copies. Not with a program in it, unless [anyway]. Async. */
    fun eject(installId: String, folder: String, anyway: Boolean = false, done: (FolderTree.Ejected) -> Unit = {}) {
        val m = mounts[FolderServer.key(installId, folder)] ?: return done(FolderTree.Ejected.DONE)
        thread(name = "folder-eject", isDaemon = true) { done(ejectNow(m, anyway, EJECT_WAIT_MS)) }
    }

    private fun ejectNow(m: Mount, anyway: Boolean, waitMs: Long, mostMs: Long = Long.MAX_VALUE / 4): FolderTree.Ejected {
        val key = FolderServer.key(m.installId, m.folder.id)
        synchronized(this) {
            val phase = state.value[key]?.phase
            if (mounts[key] !== m || phase == Phase.EJECTING && !anyway) return FolderTree.Ejected.IN_USE
            set(key, State(Phase.EJECTING))
        }
        val r = try {
            m.tree.eject(anyway, waitMs, mostMs)
        } catch (t: Throwable) {
            Log.w(TAG, "folders: ejecting $key failed", t)
            if (anyway) FolderTree.Ejected.UNSENT else FolderTree.Ejected.IN_USE
        }
        if (anyway || r == FolderTree.Ejected.DONE) drop(key, m, State()) else set(key, State(Phase.MOUNTED))
        return r
    }

    /**
     * The distro (null: every one) is being closed, its programs have ended.
     * What doesn't get to the other machine now goes with the next mount.
     * Blocking.
     */
    fun close(installId: String?, waitMs: Long = CLOSE_WAIT_MS) {
        val all = mounts.values.filter { installId == null || it.installId == installId }
        val ends = all.map { m ->
            thread(name = "folder-eject") {
                ejectNow(m, anyway = true, waitMs, CLOSE_MOST_MS)
                val left = unsent(m.installId, m.folder.id).files
                if (left > 0) say(app.resources.getQuantityString(R.plurals.folders_unsent_closed, left, left, m.folder.name))
            }
        }
        for (t in ends) {
            t.join(QUICK_MS)
            while (t.isAlive) {
                left.value = all.groupingBy { it.installId }.fold(0) { n, m -> n + m.tree.unsent().files }.filterValues { it > 0 }
                t.join(LOOK_MS)
            }
        }
        left.value = emptyMap()
        if (installId != null) FolderGate.ended(installId) else FolderGate.done().forEach(FolderGate::ended)
    }

    /**
     * [folder] isn't a remote folder any more; nothing runs in the distro and
     * it isn't mounted. Files that never got to the other machine are put
     * where programs had it, and how many is returned. Blocking.
     */
    fun removed(installId: String, folder: RemoteFolder): Int {
        val store = InstallationStore(app)
        val base = FolderStore(store).base(installId, folder.id)
        if (!base.exists()) return 0
        val place = RootShell.resolveInRootfs(store.rootfsDir(installId), folder.at)
        var n = 0
        if (place != null) {
            val kept = FolderKept(base, LocalDisk)
            fun put(path: String, file: String): Boolean {
                // Its path is bytes of the other machine, as Latin-1.
                val to = File(place, String(path.toByteArray(Charsets.ISO_8859_1)))
                var free = to
                var i = 1
                while (free.exists()) free = File(to.path + ".${i++}")
                free.parentFile?.mkdirs()
                return File(file).renameTo(free).also { if (it) n++ }
            }
            runCatching { kept.handOver("$base/tree", ::put) }.onFailure { Log.w(TAG, "folders: files stay: $it") }
        }
        if (FolderKept(base, LocalDisk).count("$base/tree") == 0) LocalDisk.remove(base.path, itself = true)
        // Made for the bind; stays if something is in it.
        place?.delete()
        return n
    }

    /** The distro is being deleted, and what is left here with it. */
    fun forget(installId: String) {
        for ((key, m) in mounts) if (m.installId == installId) drop(key, m, State())
        FolderGate.ended(installId)
    }

    // ---- what it is doing ----

    /** Files of [folder] that aren't on the other machine yet; while it isn't mounted, ones that wait for the next mount. Reads files. */
    fun unsent(installId: String, folder: String): FolderTree.Unsent {
        mounts[FolderServer.key(installId, folder)]?.let { return it.tree.unsent() }
        val base = FolderStore(app).base(installId, folder)
        if (!File(base, "kept.json").exists() && !File(base, FolderKept.JOURNAL).exists()) return FolderTree.Unsent(0, 0, 0)
        return FolderTree.Unsent(FolderKept(base, LocalDisk).count("$base/tree"), 0, 0)
    }

    /** Uploads that failed, once more. */
    fun retry(installId: String, folder: String) {
        mounts[FolderServer.key(installId, folder)]?.let { m -> thread(isDaemon = true) { runCatching { m.tree.networkChanged() } } }
    }

    /** A screen or window of TAWC came to the front. */
    fun onScreenResumed() {
        for (m in mounts.values) if (m.link.askAgain()) m.tree.networkChanged() else m.tree.wakeTimer()
    }

    /** For [FolderKept] of a folder that isn't mounted. */
    private object LocalDisk : FolderDisk {
        override fun lstat(path: String): FolderDisk.Stat? =
            FolderNative.lstat(path.bytes())?.let(FolderDisk::stat)
        override fun place(staging: String, path: String, size: Long, mode: Int, atime: Long, mtime: Long) = -Errno.EROFS
        override fun mkdir(path: String, mode: Int) = -Errno.EROFS
        override fun symlink(target: String, path: String) = -Errno.EROFS
        override fun unlink(path: String) = -Errno.EROFS
        override fun rmdir(path: String) = -Errno.EROFS
        override fun rename(from: String, to: String) = FolderNative.rename(from.bytes(), to.bytes())
        override fun chmod(path: String, mode: Int) = -Errno.EROFS
        override fun truncate(path: String, size: Long) = -Errno.EROFS
        override fun utimens(path: String, atime: Long, atimeNs: Long, mtime: Long, mtimeNs: Long) = -Errno.EROFS
        override fun remove(path: String, itself: Boolean) = FolderNative.remove(path.bytes(), itself)
        private fun String.bytes() = toByteArray(Charsets.ISO_8859_1)
        override fun read(path: String) = fail(Errno.EROFS)
        override fun write(path: String) = fail(Errno.EROFS)
        override fun sync(path: String) = -Errno.EROFS
        override fun writing(path: String) = false
        override fun watch(path: String) = -Errno.EROFS
    }

    // ---- the network ----

    /** Another network, or a VPN more or less: what was connected is over, and the way may be the other one. */
    private suspend fun followNetwork() {
        var before: Network? = null
        combine(defaultNetwork(), ZeroTier.state) { n, _ -> n }.collectLatest { n ->
            delay(SETTLE_MS)
            val changed = n != null && n != before
            val first = before == null
            if (n != null) before = n
            for (m in mounts.values) {
                if (stateOf(m.installId, m.folder.id).phase != Phase.MOUNTED) continue
                if (changed && !first || m.link.hasMoved()) m.tree.networkChanged()
            }
        }
    }

    private fun defaultNetwork() = callbackFlow<Network?> {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        trySend(cm.activeNetwork)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(network)
            }
            override fun onLost(network: Network) {
                trySend(null)
            }
        }
        val registered = runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "folders: no network callback: $it") }.isSuccess
        awaitClose { if (registered) cm.unregisterNetworkCallback(callback) }
    }.conflate()
}
