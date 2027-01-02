package me.phie.tawc.launcher

import android.content.Context
import android.os.FileObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.terminal.Runs
import java.io.File

/**
 * The tiles of each distro as last read, so that a page shows them at once.
 * Read again when a page asks, when tiles are changed anywhere, and when
 * packages come or go while [watch]ed: the reading also decides which app
 * opens a file ([FileDefaults]). Main thread.
 */
object AppLists {
    /** Where packages, the app installer and the user put apps. */
    private val DIRS = listOf("usr/share/applications", "usr/local/share/applications", "root/.local/share/applications")

    /** A package brings several files. */
    private const val SETTLE_MS = 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lists = HashMap<String, MutableStateFlow<List<LauncherEntry>?>>()
    private val groups = HashMap<String, MutableStateFlow<List<TileGroup>>>()
    private val reading = HashMap<String, Job>()
    private lateinit var app: Context

    /** `Application.onCreate`. */
    fun init(context: Context) {
        app = context.applicationContext
        fun again() = lists.keys.toList().forEach { if (it == watched?.first) refresh(it) }
        scope.launch { WebApps.iconsFound.collect { again() } }
        scope.launch { SyncEngine.changes.collect { again() } }
        scope.launch { LauncherStore.writes.collect { again() } }
        scope.launch { Runs.changes.collect { again() } }
    }

    /** Null until they were read first. */
    fun of(id: String): StateFlow<List<LauncherEntry>?> = flow(id)

    /** The groups those are in, as the user arranged them. */
    fun groups(id: String): StateFlow<List<TileGroup>> = groupFlow(id)

    private fun groupFlow(id: String) = groups.getOrPut(id) { MutableStateFlow(TileGroup.USUAL) }

    private fun flow(id: String) = lists.getOrPut(id) { MutableStateFlow(null) }

    fun refresh(id: String) {
        // What an older reading found may be from before a change.
        reading[id]?.cancel()
        reading[id] = scope.launch {
            val (list, arranged) = withContext(Dispatchers.IO) {
                AppIcons.dropStale()
                val inst = InstallationStore(app).load(id)?.takeIf { it.state == Installation.State.READY } ?: return@withContext null to null
                runCatching { LauncherEntry.list(app, inst) }.getOrNull() to LauncherStore(app).load(id)?.allGroups
            }
            if (arranged != null) groupFlow(id).value = arranged
            if (list != null) flow(id).value = list
            if (watched?.first == id) follow(id)
        }
    }

    /** Shows a change at once, before it was read back. */
    fun change(id: String, entry: String, to: (LauncherEntry) -> LauncherEntry) {
        val f = flow(id)
        f.value = f.value?.map { if (it.id == entry) to(it) else it }
    }

    /** [change] for the groups. */
    fun changeGroups(id: String, to: (List<TileGroup>) -> List<TileGroup>) {
        groupFlow(id).let { it.value = to(it.value) }
    }

    /** Who follows which distro's files now. */
    private var watched: Pair<String, Any>? = null
    private var dirs: List<File> = emptyList()
    private var observer: FileObserver? = null
    private var soon: Job? = null

    /** Follows [id]'s packages until [unwatch]. */
    fun watch(id: String, owner: Any) {
        if (watched?.first != id) stop()
        watched = id to owner
        refresh(id)
    }

    fun unwatch(owner: Any) {
        if (watched?.second !== owner) return
        stop()
        watched = null
    }

    private fun stop() {
        observer?.stopWatching()
        observer = null
        dirs = emptyList()
        soon?.cancel()
    }

    private fun follow(id: String) {
        val rootfs = LauncherStore(app).rootfs(id)
        val now = DIRS.map { File(rootfs, it) }.filter { it.isDirectory }
        if (now == dirs) return
        observer?.stopWatching()
        dirs = now
        observer = if (now.isEmpty()) null else {
            val mask = FileObserver.CLOSE_WRITE or FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO
            object : FileObserver(now, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path?.endsWith(".desktop") != true) return
                    scope.launch(Dispatchers.Main) {
                        soon?.cancel()
                        soon = scope.launch {
                            delay(SETTLE_MS)
                            refresh(id)
                        }
                    }
                }
            }.also { it.startWatching() }
        }
    }
}
