package me.phie.tawc.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Why something in a rootfs is alive. Carries what the notification shows. */
sealed interface Reason {
    data class Terminal(val distroId: String) : Reason
    /** [distroId] null: unknown. */
    data class Command(val label: String, val distroId: String? = null) : Reason
    /** [byDistro]: windows whose distro is known. */
    data class Compositor(val windowCount: Int, val byDistro: Map<String, Int> = emptyMap()) : Reason
    /** Remote access running for [distroId] with [clients] logged in. */
    data class Remote(val distroId: String, val clients: Int) : Reason
    /** ZeroTier networks connected; one notification line each. */
    data class ZeroTier(val networks: List<Network>) : Reason {
        /** [distros]: those linked to it. */
        data class Network(val line: String, val distros: Set<String>)
    }
    /** A remote folder of [distroId] is mounted. Shown in its notification, but nobody's reason to stay: it goes when nothing else runs there. */
    data class Folders(val distroId: String) : Reason
}

/** One acquired [Reason]. [release] is idempotent and thread-safe. */
interface Hold {
    /** Swap the reason this hold reports (e.g. a new window count). */
    fun update(reason: Reason)
    fun release()
}

/**
 * Process-wide registry of everything alive in a rootfs. While it is
 * non-empty [SessionService] runs in the foreground; see
 * notes/session-service.md.
 *
 * Callable from any thread. The registry never touches Android itself:
 * [starter] (set once by [SessionService.install]) is invoked, outside
 * the lock, on every acquire that finds no service alive. The starter
 * must serialise with the service's stop on the main thread — see
 * [SessionService.install].
 */
object SessionHolds {
    private val lock = Any()
    private val holds = LinkedHashMap<Hold, Reason>()
    private val state = MutableStateFlow<List<Reason>>(emptyList())
    /** The live [SessionService] instance, as an opaque token. */
    private var service: Any? = null

    @Volatile
    var starter: (() -> Unit)? = null

    val reasons: StateFlow<List<Reason>> = state.asStateFlow()

    /** Bumped by every [acquire]: lets Exit notice something new started. */
    @Volatile
    var acquisitions = 0L
        private set

    /**
     * Something that takes no hold started in a rootfs (Syncthing, with a
     * service of its own): counts as an acquisition, so Exit's later kill
     * passes leave it alone like any program started after Exit.
     */
    fun noteStart() {
        synchronized(lock) { acquisitions++ }
    }

    fun acquire(reason: Reason): Hold {
        val hold = HoldImpl()
        val start = synchronized(lock) {
            acquisitions++
            holds[hold] = reason
            publish()
            service == null
        }
        if (start) starter?.invoke()
        return hold
    }

    /** Service side: [token]'s `onCreate`. */
    internal fun serviceStarted(token: Any) = synchronized(lock) { service = token }

    /**
     * Service side: if nothing is held, mark the service dead and return
     * true — the caller must then stop. Atomic with [acquire], so an
     * acquire racing the stop either keeps the service or starts a new one.
     */
    internal fun serviceStopIfIdle(token: Any): Boolean = synchronized(lock) {
        if (holds.isNotEmpty()) return false
        if (service === token) service = null
        true
    }

    /**
     * Service side: [token]'s `onDestroy`. Only clears its own
     * registration — a successor may already be up.
     */
    internal fun serviceStopped(token: Any) = synchronized(lock) {
        if (service === token) service = null
    }

    private fun publish() {
        state.value = holds.values.toList()
    }

    private class HoldImpl : Hold {
        override fun update(reason: Reason) = synchronized(lock) {
            if (holds.containsKey(this)) {
                holds[this] = reason
                publish()
            }
        }

        override fun release() = synchronized(lock) {
            if (holds.remove(this) != null) publish()
        }
    }

    /** Unit tests only: forget everything. */
    internal fun resetForTest() = synchronized(lock) {
        holds.clear()
        service = null
        starter = null
        publish()
    }
}

/** What one notification says ([of]). */
data class SessionSummary(
    val terminals: Int = 0,
    val windows: Int = 0,
    val commands: List<String> = emptyList(),
    /** Guest processes that outlived every hold. */
    val strays: Int = 0,
    /** Remote access on (at most one agent), and its logged-in clients. */
    val remote: Boolean = false,
    val remoteClients: Int = 0,
    /** One line per connected ZeroTier network. */
    val zerotier: List<String> = emptyList(),
    /** Mounted remote folders. */
    val folders: Int = 0,
) {
    companion object {
        /** The key of what belongs to no distro. No distro id is empty. */
        const val OWN = ""

        /**
         * What to show, by distro id, one notification each; [OWN] for a
         * network no distro is linked to. [strays]: leftover processes, by
         * distro too. A display server alone is nothing by name.
         */
        fun of(reasons: List<Reason>, strays: Map<String, Int> = emptyMap()): Map<String, SessionSummary> {
            val all = LinkedHashMap<String, SessionSummary>()
            fun add(key: String, change: (SessionSummary) -> SessionSummary) {
                all[key] = change(all[key] ?: SessionSummary())
            }
            for (r in reasons) {
                when (r) {
                    is Reason.Terminal -> add(r.distroId) { it.copy(terminals = it.terminals + 1) }
                    is Reason.Command -> add(r.distroId ?: OWN) { it.copy(commands = it.commands + r.label) }
                    is Reason.Compositor ->
                        for ((id, n) in r.byDistro) if (n > 0) add(id) { it.copy(windows = it.windows + n) }
                    is Reason.Remote ->
                        add(r.distroId) { it.copy(remote = true, remoteClients = it.remoteClients + r.clients) }
                    is Reason.Folders -> add(r.distroId) { it.copy(folders = it.folders + 1) }
                    is Reason.ZeroTier -> {}
                }
            }
            for ((id, n) in strays) if (n > 0) add(id) { it.copy(strays = it.strays + n) }
            // Networks go with the distros that use them, running ones first.
            for (n in reasons.filterIsInstance<Reason.ZeroTier>().flatMap { it.networks }) {
                val users = n.distros.filter { it in all }.ifEmpty { listOfNotNull(n.distros.minOrNull()) }
                for (id in users.ifEmpty { listOf(OWN) }) add(id) { it.copy(zerotier = it.zerotier + n.line) }
            }
            return all
        }
    }
}
