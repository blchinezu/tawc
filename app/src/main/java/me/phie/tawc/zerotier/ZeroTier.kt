package me.phie.tawc.zerotier

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.phie.tawc.AndoBrokers
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.session.Hold
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.tasks.ProcessScanner
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * TAWC's ZeroTier networks: which are configured, which the tunnel
 * should carry ("connected") and which it does. See notes/zerotier.md.
 *
 * The node runs while the ZeroTier screen is open or a network is
 * connected; it joins every configured network, so their status and
 * authorization show even when the tunnel doesn't carry them. Connected
 * networks that are ready go into one [ZtVpnService] tunnel covering only
 * TAWC. Networks connected with "Route all traffic" add a default route;
 * tawcroot then ties their distros' connections to the tunnel
 * ([ZtPolicy]), other distros' connections and TAWC's own go around it,
 * and their distros are shut down when the tunnel loses them.
 *
 * Mutating calls are main-thread only. [state], [isReady] and
 * [networksFor] are safe from any thread.
 */
object ZeroTier {
    private const val TAG = "tawc"
    private const val NODE_STOP_DELAY_MS = 10_000L
    private const val IDLE_CHECK_MS = 15_000L
    private const val IDLE_GRACE_MS = 30_000L
    /** A fresh route-all connection gets this long before its exit counts as down. */
    private const val EXIT_GRACE_MS = 30_000L
    private const val SHUTDOWN_GRACE_MS = 5_000L

    data class State(
        val node: ZtNodeStatus = ZtNodeStatus(),
        val networks: List<ZtNetwork> = emptyList(),
        /** Networks the tunnel should carry, in connect order; true when connected by hand. */
        val wanted: Map<String, Boolean> = emptyMap(),
        /** Wanted networks connected with "Route all traffic" (fixed at connect time). */
        val routeAll: Set<String> = emptySet(),
        /** Wanted networks connected with "Share with all apps" (fixed at connect time). */
        val shared: Set<String> = emptySet(),
        /** Networks the established tunnel carries. */
        val inTunnel: Set<String> = emptySet(),
        /** The tunnel's interface index (0: none), straight from establishing it. */
        val tunIndex: Int = 0,
        /** Why a wanted network isn't carried, when not just "still connecting". */
        val problems: Map<String, String> = emptyMap(),
        /** Route-all networks whose exit node stopped answering, and since when. */
        val exitDown: Map<String, Long> = emptyMap(),
        /** Why the node didn't start, if it didn't. */
        val nodeError: String? = null,
    )

    private lateinit var app: Context
    private lateinit var store: ZtStore
    lateinit var history: ZtHistory
        private set
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var uiUsers = 0
    private var nodeRunning = false
    private var hold: Hold? = null
    private var tunnelSpec: ZtTunnelSpec? = null
    private val connectedAt = HashMap<String, Long>()
    private val idleRounds = HashMap<String, Int>()
    private val exitSeen = HashSet<String>()
    private val distroLabels = HashMap<String, String>()

    fun init(context: Context) {
        app = context.applicationContext
        val dir = File(app.filesDir, "zerotier")
        store = ZtStore(File(dir, "networks.json"))
        history = ZtHistory(File(dir, "history.jsonl"))
        _state.value = State(networks = store.load())
        // Leftovers from a previous process: no tunnel now.
        writePolicies()
    }

    private val initialized get() = ::app.isInitialized

    fun label(id: String): String = _state.value.networks.find { it.id == id }?.label ?: id

    private fun distroLabel(id: String): String = distroLabels.getOrPut(id) {
        InstallationStore(app).load(id)?.let { DistroRegistry.displayLabel(it) } ?: id
    }

    /** The networks linked to [distroId]. */
    fun networksFor(distroId: String): List<ZtNetwork> =
        if (!initialized) emptyList() else _state.value.networks.filter { distroId in it.distros }

    /** The network that routes all of [distroId]'s traffic, by its settings. */
    fun routeAllNetworkFor(distroId: String): ZtNetwork? = networksFor(distroId).firstOrNull { it.routeAll }

    /** The route-all network [distroId] is connected through right now, if any. */
    fun connectedRouteAllFor(distroId: String): ZtNetwork? {
        val st = _state.value
        return networksFor(distroId).firstOrNull { it.id in st.routeAll }
    }

    /** The network blocking ando in [distroId], if any. */
    fun andoBlockedBy(distroId: String): ZtNetwork? =
        networksFor(distroId).firstOrNull { it.routeAll && it.blockAndo }

    /** True when every network linked to [distroId] is in the tunnel (or none is linked). */
    fun isReady(distroId: String): Boolean {
        val st = _state.value
        return networksFor(distroId).all { it.id in st.inTunnel }
    }

    /** TAWC's addresses in networks not linked to [distroId]. */
    fun foreignAddresses(distroId: String): Set<String> {
        val st = _state.value
        val own = networksFor(distroId).map { it.id }.toSet()
        return st.node.networks.values.filter { it.id !in own }.flatMap { n -> n.addresses.map { it.ip } }.toSet()
    }

    /** A network other than [except] that already routes all of [distroId]'s traffic. */
    fun otherRouteAllFor(distroId: String, except: String): ZtNetwork? =
        _state.value.networks.firstOrNull { it.id != except && it.routeAll && distroId in it.distros }

    // --- The screen -------------------------------------------------------

    fun acquireUi() {
        uiUsers++
        updateNode()
    }

    fun releaseUi() {
        uiUsers = (uiUsers - 1).coerceAtLeast(0)
        updateNode()
    }

    /** False when [raw] isn't a network id or the network is already listed. */
    fun addNetwork(raw: String): Boolean {
        val id = ZtNetwork.normalizeId(raw) ?: return false
        if (_state.value.networks.any { it.id == id }) return false
        saveNetworks(_state.value.networks + ZtNetwork(id))
        history.add(app.getString(R.string.zt_history_added, id))
        if (nodeRunning) NativeBridge.nativeZtJoin(id)
        return true
    }

    fun removeNetwork(id: String) {
        disconnect(id, app.getString(R.string.zt_why_removed))
        saveNetworks(_state.value.networks.filterNot { it.id == id })
        if (nodeRunning) NativeBridge.nativeZtLeave(id)
        history.add(app.getString(R.string.zt_history_removed, id))
    }

    fun updateNetwork(network: ZtNetwork) {
        saveNetworks(_state.value.networks.map { if (it.id == network.id) network else it })
    }

    /** Drops [distroId] from every network (the distro is gone). */
    fun forgetDistro(distroId: String) {
        if (!initialized) return
        main.post {
            distroLabels.remove(distroId)
            val nets = _state.value.networks
            if (nets.any { distroId in it.distros }) saveNetworks(nets.map { it.copy(distros = it.distros - distroId) })
        }
    }

    private fun saveNetworks(networks: List<ZtNetwork>) {
        val before = _state.value.networks
        store.save(networks)
        _state.update { it.copy(networks = networks) }
        writePolicies()
        // ando blocking follows the settings.
        if (before.map { Triple(it.routeAll, it.blockAndo, it.distros) } != networks.map { Triple(it.routeAll, it.blockAndo, it.distros) }) {
            thread(name = "tawc-zt-ando", isDaemon = true) { AndoBrokers.refresh(app) }
        }
    }

    // --- Conflicts ---------------------------------------------------------

    /** What connecting some networks has to disconnect first. */
    data class Conflict(
        /** Connected networks in the way. */
        val networks: List<ZtNetwork>,
        /** Distros routing all traffic through those, which would shut down. */
        val distros: List<String>,
    )

    private fun incompatible(aShared: Boolean, aAll: Boolean, bShared: Boolean, bAll: Boolean) =
        ZtNetwork.incompatible(aShared, aAll, bShared, bAll)

    /** True when [ids] can't all be connected at once, whatever else is. */
    fun clashAmong(ids: Collection<String>): Pair<ZtNetwork, ZtNetwork>? {
        val nets = ids.mapNotNull { id -> _state.value.networks.find { it.id == id } }
        for (i in nets.indices) for (j in 0 until i) {
            val a = nets[i]
            val b = nets[j]
            if (incompatible(a.share, a.routeAll, b.share, b.routeAll)) return a to b
        }
        return null
    }

    /**
     * The connected networks that must go before [ids] can connect (with
     * their current settings; connected ones keep theirs), or null.
     */
    fun conflictsFor(ids: Collection<String>): Conflict? {
        val st = _state.value
        val incoming = ids.filter { it !in st.wanted }.mapNotNull { id -> st.networks.find { it.id == id } }
        val clash = st.wanted.keys.filter { w ->
            incoming.any { n -> incompatible(n.share, n.routeAll, w in st.shared, w in st.routeAll) }
        }
        if (clash.isEmpty()) return null
        val nets = clash.mapNotNull { id -> st.networks.find { it.id == id } }
        val distros = clash.filter { it in st.routeAll }
            .flatMap { id -> st.networks.find { it.id == id }?.distros.orEmpty() }
            .distinct()
            .map { distroLabel(it) }
        return Conflict(nets, distros)
    }

    // --- Connecting --------------------------------------------------------

    /**
     * Puts [ids] into the tunnel once they're ready. The caller has the
     * VPN permission ([android.net.VpnService.prepare] returned null).
     * [manual]: connected by hand, so never disconnected automatically.
     * "Route all traffic" is taken from the settings now and kept until
     * the network disconnects.
     */
    fun connect(ids: Collection<String>, manual: Boolean, resolve: Boolean = false) {
        if (resolve) {
            conflictsFor(ids)?.let { c ->
                val why = app.getString(R.string.zt_why_replaced, ids.joinToString { label(it) })
                disconnectMany(c.networks.map { it.id }, why)
            }
        }
        val st = _state.value
        val wanted = LinkedHashMap(st.wanted)
        val routeAll = HashSet(st.routeAll)
        val shared = HashSet(st.shared)
        for (id in ids) {
            val was = wanted[id]
            wanted[id] = was == true || manual
            if (was == null) {
                connectedAt[id] = System.currentTimeMillis()
                exitSeen.remove(id)
                val cfg = st.networks.find { it.id == id }
                if (cfg?.routeAll == true) routeAll += id
                if (cfg?.share == true) shared += id
                history.add(app.getString(R.string.zt_history_connecting, label(id)))
            }
        }
        _state.update { it.copy(wanted = wanted, routeAll = routeAll, shared = shared) }
        // An exit node that never answers doesn't change the node's status:
        // look again once its grace is over.
        if (routeAll.isNotEmpty()) main.postDelayed({ refresh() }, EXIT_GRACE_MS + 1_000)
        updateNode()
        if (nodeRunning) for (id in ids) NativeBridge.nativeZtJoin(id)
        refresh()
        scheduleIdleCheck()
    }

    fun disconnect(id: String, why: String) = disconnectMany(listOf(id), why)

    private fun disconnectMany(ids: Collection<String>, why: String, shutDown: Boolean = true) {
        val st = _state.value
        val gone = ids.filter { it in st.wanted }
        if (gone.isEmpty()) return
        val goneSet = gone.toSet()
        // Route-all distros of these networks lose their way out.
        val doomed = if (!shutDown) emptySet() else {
            gone.filter { it in st.routeAll }
                .flatMap { id -> st.networks.find { it.id == id }?.distros.orEmpty() }
                .toSet()
        }
        _state.update {
            it.copy(
                wanted = it.wanted - goneSet,
                routeAll = it.routeAll - goneSet,
                shared = it.shared - goneSet,
                problems = it.problems - goneSet,
                exitDown = it.exitDown - goneSet,
            )
        }
        for (id in gone) {
            connectedAt.remove(id)
            idleRounds.remove(id)
            exitSeen.remove(id)
            ZtAlerts.clear(app, ZtAlerts.exitId(id))
            history.add(app.getString(R.string.zt_history_disconnected, label(id), why))
        }
        applyTunnel()
        publish()
        // Policies already refuse their connections; now stop them.
        for (d in doomed) shutDownDistro(d, why)
        updateNode()
    }

    /** From any thread: the notification's Exit (which kills everything itself). */
    fun disconnectAll(why: String) {
        if (!initialized) return
        main.post { disconnectMany(_state.value.wanted.keys.toList(), why, shutDown = false) }
    }

    /**
     * Stops every process of [distroId]: ask (SIGTERM), then force
     * (SIGKILL) after [SHUTDOWN_GRACE_MS]. Its connections can't leak
     * meanwhile: they're bound to a tunnel interface that is gone, and its
     * policy refuses new ones.
     */
    private fun shutDownDistro(distroId: String, why: String) {
        val name = distroLabel(distroId)
        val time = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())
        history.add(app.getString(R.string.zt_history_shutdown, name, why))
        ZtAlerts.show(app, ZtAlerts.shutdownId(distroId), app.getString(R.string.zt_alert_shutdown, name, time, why))
        RemoteSession.stopFor(distroId)
        thread(name = "tawc-zt-shutdown", isDaemon = true) {
            try {
                val installs = InstallationStore(app)
                val inst = installs.load(distroId) ?: return@thread
                fun own() = ProcessScanner.scan(app, listOf(inst)).processes.filter { it.ownerInstallId == distroId }
                for (p in own()) runCatching { Os.kill(p.pid, OsConstants.SIGTERM) }
                val deadline = System.currentTimeMillis() + SHUTDOWN_GRACE_MS
                while (System.currentTimeMillis() < deadline && own().isNotEmpty()) {
                    Thread.sleep(250)
                }
                ProcessScanner.killAllInRootfs(
                    rootfsPath = installs.rootfsDir(distroId).absolutePath,
                    installId = distroId,
                    includeChroot = false,
                    log = {},
                )
            } catch (t: Throwable) {
                Log.w(TAG, "zerotier: shutting down $distroId failed", t)
            }
        }
    }

    // --- Node and tunnel ---------------------------------------------------

    private fun updateNode() {
        val need = uiUsers > 0 || _state.value.wanted.isNotEmpty()
        if (need) {
            main.removeCallbacks(stopNode)
            if (!nodeRunning) startNode()
        } else if (nodeRunning) {
            main.removeCallbacks(stopNode)
            main.postDelayed(stopNode, NODE_STOP_DELAY_MS)
        }
    }

    private fun startNode() {
        val error = NativeBridge.nativeZtStart(File(app.filesDir, "zerotier/node").absolutePath)
        if (error != null) {
            Log.w(TAG, "zerotier: node start failed: $error")
            _state.update { it.copy(nodeError = error) }
            return
        }
        nodeRunning = true
        _state.update { it.copy(nodeError = null) }
        for (n in _state.value.networks) NativeBridge.nativeZtJoin(n.id)
        refresh()
    }

    private val stopNode = Runnable {
        if (uiUsers == 0 && _state.value.wanted.isEmpty() && nodeRunning) {
            NativeBridge.nativeZtStop()
            nodeRunning = false
            _state.update { it.copy(node = ZtNodeStatus()) }
        }
    }

    /** From the node's thread. */
    fun onNativeChanged() {
        if (initialized) main.post { refresh() }
    }

    private fun refresh() {
        if (!nodeRunning) return
        val node = ZtNodeStatus.parse(NativeBridge.nativeZtStatus())
        var renamed = false
        val nets = _state.value.networks.map { n ->
            val name = node.networks[n.id]?.name.orEmpty()
            if (name.isNotEmpty() && name != n.name) {
                renamed = true
                n.copy(name = name)
            } else {
                n
            }
        }
        if (renamed) store.save(nets)
        _state.update { it.copy(node = node, networks = nets) }
        watchExits()
        applyTunnel()
        publish()
    }

    /** Re-derives what the tunnel carries; (re)establishes, updates or stops it. */
    private fun applyTunnel() {
        val st = _state.value
        val problems = HashMap(st.problems.filterKeys { it in st.wanted })
        val carried = ArrayList<ZtNetStatus>()
        for (id in st.wanted.keys) {
            val n = st.node.networks[id]
            if (n == null || !n.usable) continue
            val clash = carried.firstOrNull { c -> ZtTunnelSpec.firstOverlap(listOf(c, n)) != null }
            when {
                clash != null -> problems[id] = app.getString(R.string.zt_problem_overlap, label(clash.id))
                id in st.routeAll && n.defaultVia == null -> problems[id] = app.getString(R.string.zt_problem_no_default)
                else -> {
                    problems.remove(id)
                    carried += n
                }
            }
        }
        _state.update { it.copy(problems = problems) }
        val spec = if (carried.isEmpty()) null else ZtTunnelSpec.of(carried, st.routeAll, st.shared)
        if (spec == tunnelSpec) return
        tunnelSpec = spec
        when {
            spec == null -> {
                ZtVpnService.stop(app)
                NativeBridge.nativeZtClearTunnel()
                _state.update { it.copy(inTunnel = emptySet(), tunIndex = 0) }
                setAppBypass(false)
                writePolicies()
            }
            // A new interface each time (apps can't add addresses to a
            // running VPN): a route-all distro's open connections, bound
            // to the old one, fail once and reconnect; none leaks.
            else -> ZtVpnService.apply(app, spec)
        }
    }

    /** [ZtVpnService]: the tunnel now carries [spec]. */
    internal fun onTunnelUp(spec: ZtTunnelSpec, tunIndex: Int) {
        val before = _state.value.inTunnel
        val now = spec.networkIds.toSet()
        _state.update { it.copy(inTunnel = now, tunIndex = tunIndex) }
        for (id in now - before) history.add(app.getString(R.string.zt_history_connected, label(id)))
        setAppBypass(spec.bypassApp)
        writePolicies()
        publish()
    }

    /** [ZtVpnService]: establishing failed (no permission, bad config). */
    internal fun onTunnelFailed(message: String) {
        Log.w(TAG, "zerotier: tunnel failed: $message")
        tunnelSpec = null
        _state.update { it.copy(inTunnel = emptySet(), tunIndex = 0) }
        setAppBypass(false)
        disconnectMany(_state.value.wanted.keys.toList(), message)
    }

    /** [ZtVpnService]: another app took the VPN, or it was switched off. */
    internal fun onRevoked() {
        tunnelSpec = null
        NativeBridge.nativeZtClearTunnel()
        val wanted = _state.value.wanted.keys.toList()
        _state.update { it.copy(inTunnel = emptySet(), tunIndex = 0) }
        setAppBypass(false)
        if (wanted.isEmpty()) return
        disconnectMany(wanted, app.getString(R.string.zt_why_revoked))
        ZtAlerts.show(app, ZtAlerts.ID_REVOKED, app.getString(R.string.zt_alert_revoked))
    }

    /** Also called by the start gate before its self-test. */
    internal fun writePolicies() {
        val st = _state.value
        val carried = st.node.networks.filterKeys { it in st.inTunnel }
        val tunIndex = if (st.inTunnel.isEmpty()) 0 else st.tunIndex
        ZtPolicy.writeAll(app, st.networks, carried, st.routeAll, tunIndex, st.shared)
    }

    // --- TAWC's own traffic ------------------------------------------------

    private var bypass: ConnectivityManager.NetworkCallback? = null

    /**
     * While the tunnel carries a default route, TAWC's own process (its
     * downloads, Remote access, the compositor's helpers) is bound to the
     * phone's best non-VPN network: only distros use the tunnel. The VPN
     * owner may do this; ZeroTier's own sockets are protected anyway.
     */
    private fun setAppBypass(on: Boolean) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        if (on && bypass == null) {
            val nets = LinkedHashMap<Network, NetworkCapabilities>()
            fun rebind() {
                val best = nets.entries.maxByOrNull { (_, caps) ->
                    when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                        else -> 1
                    }
                }?.key
                runCatching { cm.bindProcessToNetwork(best) }
            }
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    nets[network] = caps
                    rebind()
                }

                override fun onLost(network: Network) {
                    nets.remove(network)
                    rebind()
                }
            }
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching {
                cm.registerNetworkCallback(req, cb, main)
                bypass = cb
            }.onFailure { Log.w(TAG, "zerotier: app bypass unavailable", it) }
        } else if (!on && bypass != null) {
            runCatching { cm.unregisterNetworkCallback(bypass!!) }
            runCatching { cm.bindProcessToNetwork(null) }
            bypass = null
        }
    }

    // --- Exit nodes --------------------------------------------------------

    /** Notes route-all exit nodes going quiet and coming back. */
    private fun watchExits() {
        val st = _state.value
        val now = System.currentTimeMillis()
        val down = HashMap(st.exitDown)
        for (id in st.routeAll) {
            if (id !in st.inTunnel) continue
            val ok = st.node.networks[id]?.exitOk == true
            if (ok) {
                exitSeen += id
                if (down.remove(id) != null) {
                    history.add(app.getString(R.string.zt_history_exit_back, label(id)))
                    ZtAlerts.clear(app, ZtAlerts.exitId(id))
                }
            } else if (id !in down && (id in exitSeen || now - (connectedAt[id] ?: now) >= EXIT_GRACE_MS)) {
                down[id] = now
                val time = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(now))
                history.add(app.getString(R.string.zt_history_exit_down, label(id)))
                ZtAlerts.show(app, ZtAlerts.exitId(id), app.getString(R.string.zt_alert_exit_down, label(id), time))
            }
        }
        if (down != st.exitDown) _state.update { it.copy(exitDown = down) }
    }

    // --- Notification ------------------------------------------------------

    private fun publish() {
        writePolicies()
        val st = _state.value
        if (st.wanted.isEmpty()) {
            hold?.release()
            hold = null
            return
        }
        val lines = st.wanted.keys.map { id -> line(st, id) }
        val reason = Reason.ZeroTier(lines)
        val h = hold
        if (h == null) hold = SessionHolds.acquire(reason) else h.update(reason)
        if (st.inTunnel.isNotEmpty()) ZtAlerts.clear(app, ZtAlerts.ID_REVOKED)
    }

    private fun line(st: State, id: String): String {
        val label = label(id)
        val node = st.node.networks[id]
        val down = st.exitDown[id]
        return when {
            id in st.inTunnel && down != null ->
                app.getString(R.string.zt_line_exit_down, label, SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(down)))
            id in st.inTunnel && id in st.shared && id in st.routeAll -> app.getString(R.string.zt_line_shared_all, label)
            id in st.inTunnel && id in st.shared -> app.getString(R.string.zt_line_shared, label)
            id in st.inTunnel && id in st.routeAll -> {
                val distros = st.networks.find { it.id == id }?.distros.orEmpty().map { distroLabel(it) }.sorted()
                app.getString(R.string.zt_line_all_traffic, label, distros.joinToString())
            }
            id in st.inTunnel -> app.getString(R.string.zt_line_connected, label)
            st.problems[id] != null -> app.getString(R.string.zt_line_problem, label, st.problems[id])
            node?.status == "ACCESS_DENIED" -> app.getString(R.string.zt_line_not_authorized, label)
            else -> app.getString(R.string.zt_line_connecting, label)
        }
    }

    // --- Automatic disconnect ---------------------------------------------

    private val idleCheck = object : Runnable {
        override fun run() {
            checkIdle()
            if (_state.value.wanted.values.any { !it }) main.postDelayed(this, IDLE_CHECK_MS)
        }
    }

    private fun scheduleIdleCheck() {
        main.removeCallbacks(idleCheck)
        main.postDelayed(idleCheck, IDLE_CHECK_MS)
    }

    /**
     * Networks connected by a distro start, with "Disconnect when the last
     * distro stops" on, go once none of their distros has a process for
     * two checks in a row (and they've been up a while: the program may
     * still be starting).
     */
    private fun checkIdle() {
        val st = _state.value
        val now = System.currentTimeMillis()
        val candidates = st.wanted.filter { (id, manual) ->
            !manual &&
                st.networks.find { it.id == id }?.autoDisconnect != false &&
                now - (connectedAt[id] ?: now) >= IDLE_GRACE_MS
        }.keys
        if (candidates.isEmpty()) return
        val distros = candidates.flatMap { id -> st.networks.find { it.id == id }?.distros.orEmpty() }.toSet()
        thread(name = "tawc-zt-idle", isDaemon = true) {
            val busy = try {
                val installStore = InstallationStore(app)
                val installs = distros.mapNotNull { installStore.load(it) }
                // TAWC's helpers (audio, session bus) don't keep a distro busy.
                me.phie.tawc.tasks.GuestServices.withoutServices(ProcessScanner.scan(app, installs).processes)
                    .mapNotNull { it.ownerInstallId }.toSet()
            } catch (t: Throwable) {
                Log.w(TAG, "zerotier: process scan failed", t)
                return@thread
            }
            main.post {
                val idle = ArrayList<String>()
                for (id in candidates) {
                    val linked = _state.value.networks.find { it.id == id }?.distros.orEmpty()
                    if (linked.any { it in busy }) {
                        idleRounds.remove(id)
                        continue
                    }
                    val rounds = (idleRounds[id] ?: 0) + 1
                    idleRounds[id] = rounds
                    if (rounds >= 2) idle += id
                }
                // Nothing left to shut down in an idle distro.
                if (idle.isNotEmpty()) disconnectMany(idle, app.getString(R.string.zt_why_idle), shutDown = false)
            }
        }
    }
}
