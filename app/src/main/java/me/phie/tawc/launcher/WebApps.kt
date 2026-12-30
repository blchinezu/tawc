package me.phie.tawc.launcher

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.PointerEmulation
import me.phie.tawc.battery.AppPower
import me.phie.tawc.install.Installation
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.syncthing.SyncthingPage
import me.phie.tawc.terminal.TerminalWindows
import me.phie.tawc.zerotier.ZeroTier
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Starting a website as an app (notes/launcher.md "Websites as apps"):
 * which address, which browser, and its icon.
 */
internal object WebApps {
    private const val TAG = "tawc-launcher"
    private const val RETRY_MS = 60_000L
    /** How long a VPN has to be up or gone before a page on screen follows. */
    private const val SETTLE_MS = 2_000L

    /** [entry] starts the site's browser, the entry [browser] called [program], on
     *  [address]; [sameWindow]: running it again reaches the window that is already open. */
    class Plan(
        val entry: LauncherEntry,
        val browser: String,
        val program: String,
        val address: String,
        val sameWindow: Boolean,
    )

    /**
     * A page TAWC logs the browser in to (Syncthing's): [link] makes the
     * address that does it, asked for when the page is about to load.
     * [reload]: load it in a window that is already open too.
     */
    class Login(val reload: Boolean, val link: () -> String)

    /** How a site was last opened. */
    data class Shown(val address: String, val kiosk: Boolean, val browser: String) {
        /** Whether it would open differently now. */
        fun differs(web: WebApp, onVpn: Boolean): Boolean = web.address(onVpn) != address || web.kiosk != kiosk

        /** Whether only the VPN changed the address: the same site, so the same page. */
        fun isOtherAddress(web: WebApp, onVpn: Boolean): Boolean =
            web.address(onVpn) != address && web.address(!onVpn) == address
    }

    /** By install and entry id. */
    private val shown = ConcurrentHashMap<String, Shown>()

    fun opened(installId: String, entry: LauncherEntry, plan: Plan) {
        val before = shown.put("$installId/${entry.id}", Shown(plan.address, entry.web?.kiosk == true, plan.browser))
        if (before?.browser != plan.browser) AppPower.settingsChanged()
    }

    /** The browser the site [id] was last opened in. */
    fun browserOf(installId: String, id: String): String? = shown["$installId/$id"]?.browser

    /**
     * The entry whose battery and display choices count for [id] where it has
     * none of its own (notes/battery.md): for a website its browser, for a
     * tile that runs in a terminal the Terminal tile; null for any other.
     * [running]: the browser it was opened in, else the one it would be
     * opened in now. Blocking.
     */
    fun followed(context: Context, inst: Installation, id: String, running: Boolean = true): String? {
        if (id == LauncherEntry.Builtin.TERM.id) return null
        val opened = browserOf(inst.id, id)
        if (running && opened != null) return opened
        if (TerminalWindows.isOpen(inst.id, id)) return LauncherEntry.Builtin.TERM.id
        val fields = LauncherStore(context).fields(inst.id, id)
        val web = fields?.web ?: WebApp.OWN.takeIf { SyncthingPage.installOf(inst.id, id) != null }
        if (web != null) return browserFor(context, inst, web.browser)?.id
        if (!running && inst.method == TawcrootMethod.KEY) {
            val terminal = fields?.terminal ?: LauncherEntry.find(context, inst, id)?.terminal
            if (terminal == true) return LauncherEntry.Builtin.TERM.id
        }
        return opened
    }

    /** What touch does in a window of the entry [id], or null for the global
     *  setting. Blocking. */
    fun pointerEmulation(context: Context, installId: String, id: String): PointerEmulation? {
        // Syncthing's page may be in another distro's browser.
        val owner = SyncthingPage.installOf(installId, id)
        val fields = LauncherStore(context).fields(owner ?: installId, if (owner != null) LauncherEntry.Builtin.SYNCTHING.id else id)
        return PointerEmulation.fromKeyOrNull(fields?.pointer) ?: WebApp.POINTER.takeIf { owner != null || fields?.web != null }
    }

    /** Whether the window of the site [id] would open differently now: a VPN
     *  was connected or disconnected since, or the entry was edited. */
    fun hasMoved(context: Context, installId: String, id: String, web: WebApp?): Boolean {
        val last = shown["$installId/$id"] ?: return false
        return web != null && last.differs(web, onVpn(context, installId))
    }

    /**
     * For as long as the window of [id] is on screen: runs [check] when the
     * site may have to go to its other address. At once for a window that
     * just came back and after an edit; a VPN that comes or goes meanwhile
     * has to stay that way for [SETTLE_MS], since a new page loses what was
     * typed. Without any network the page stays. Returns at once for
     * anything but a website.
     */
    suspend fun follow(context: Context, installId: String, id: String, check: suspend () -> Unit) {
        LauncherStore.writes.collectLatest {
            val web = withContext(Dispatchers.IO) { LauncherStore(context).load(installId)?.shortcuts?.get(id)?.web }
            if (web != null) vpnChanges(context, installId).onSettled(SETTLE_MS, check)
        }
    }

    /** Runs [check] for the VPN state now, and for every later one that lasts [settleMs]. */
    internal suspend fun Flow<Boolean?>.onSettled(settleMs: Long, check: suspend () -> Unit) {
        var first = true
        collectLatest { onVpn ->
            if (!first) delay(settleMs)
            first = false
            if (onVpn != null) check()
        }
    }

    /** [onVpn] now and whenever it changes; null without any network. */
    private fun vpnChanges(context: Context, installId: String): Flow<Boolean?> =
        combine(ZeroTier.state, defaultNetwork(context)) { zt, vpn ->
            onVpn(ZeroTier.isConnected(installId), zt.inTunnel.isNotEmpty(), vpn)
        }.distinctUntilChanged()

    /** Whether the network TAWC uses is a VPN; null: there is none. */
    private fun defaultNetwork(context: Context): Flow<Boolean?> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        trySend(defaultIsVpn(cm))
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            }
            override fun onLost(network: Network) {
                trySend(null)
            }
        }
        val registered = runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "no network callback: $it") }.isSuccess
        awaitClose { if (registered) cm.unregisterNetworkCallback(callback) }
    }.conflate()

    /** Whether there is any network for TAWC and its programs. */
    fun online(context: Context): Boolean = context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null

    private fun defaultIsVpn(cm: ConnectivityManager?): Boolean? =
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    /**
     * Whether [installId]'s programs are on a VPN: one of the distro's
     * ZeroTier networks, or another app's VPN that takes in TAWC. TAWC's
     * own tunnel with only other distros' networks doesn't count.
     */
    fun onVpn(context: Context, installId: String): Boolean {
        val vpn = defaultIsVpn(context.getSystemService(ConnectivityManager::class.java))
        return onVpn(ZeroTier.isConnected(installId), ZeroTier.state.value.inTunnel.isNotEmpty(), vpn) == true
    }

    /** [own]: a ZeroTier network of the distro is connected; [tunnel]: some
     *  distro's is; [vpn]: TAWC's network is a VPN, null without a network. */
    fun onVpn(own: Boolean, tunnel: Boolean, vpn: Boolean?): Boolean? = when {
        own -> true
        vpn == null -> null
        else -> vpn && !tunnel
    }

    /** Null when the distro has no browser. [raise]: the site's window comes
     *  forward, should it be open. Blocking. */
    fun plan(
        context: Context,
        inst: Installation,
        entry: LauncherEntry,
        login: Login? = null,
        raise: Boolean = true,
    ): Plan? {
        val web = entry.web ?: return null
        val browser = browserFor(context, inst, web.browser) ?: return null
        val kind = WebApp.kindOf(LauncherStore(context).rootfs(inst.id), browser.exec)
        val onVpn = onVpn(context, inst.id)
        val address = web.address(onVpn)
        val keepPage = shown["${inst.id}/${entry.id}"]?.isOtherAddress(web, onVpn) == true
        val started = entry.copy(
            exec = WebApp.command(browser.exec, kind, entry.id, login?.link?.invoke() ?: address, web.kiosk, raise, keepPage),
            terminal = false,
            // How it draws and its variables are the browser's: it may already run.
            env = browser.env,
            graphics = browser.graphics,
            zinkGpu = browser.zinkGpu,
        )
        return Plan(started, browser.id, browser.name.ifEmpty { browser.id }, address, kind == WebApp.Kind.GECKO)
    }

    /** Blocking. */
    fun browserFor(context: Context, inst: Installation, picked: String?): LauncherEntry? =
        browserFor(LauncherStore(context).rootfs(inst.id), LauncherEntry.list(context, inst), inst.id, picked)

    fun browserFor(rootfs: File, entries: List<LauncherEntry>, installId: String, picked: String?): LauncherEntry? =
        WebApp.browserFor(entries, picked, defaultIn(installId)) { WebApp.kindOf(rootfs, it.exec) }

    /** The default browser's entry id when it is in [installId]. */
    fun defaultIn(installId: String): String? =
        DefaultBrowser.current?.takeIf { it.installId == installId }?.desktopId

    /** TAWC's own way to the distro's VPN, for a site only reachable there. */
    fun vpnNetwork(context: Context, installId: String): Network? {
        if (!onVpn(context, installId)) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    /**
     * The icon and name of [web]'s site, from the address in use now and,
     * without an icon there, from the other one. Null when neither answers.
     * Blocking.
     */
    fun look(context: Context, installId: String, web: WebApp): WebIcon.Site? {
        val vpn = vpnNetwork(context, installId)
        val scratch = File(context.cacheDir, "icon-import")
        val tries = buildList {
            if (web.vpnUrl != null && vpn != null) add(web.vpnUrl to vpn)
            add(web.url to null)
            // A VPN without a network of its own for TAWC may still route it.
            if (web.vpnUrl != null && vpn == null && onVpn(context, installId)) add(web.vpnUrl to null)
            if (vpn != null) add(web.url to vpn)
        }
        var named: WebIcon.Site? = null
        for ((url, network) in tries) {
            val site = runCatching { WebIcon.look(WebIcon.Client(network), url, scratch) }
                .onFailure { Log.i(TAG, "no icon from a site: ${it.javaClass.simpleName}") }
                .getOrNull() ?: continue
            if (site.icon != null) return if (site.name == null && named != null) site.copy(name = named.name) else site
            if (named == null) named = site
        }
        return named
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val looked = ConcurrentHashMap<String, Long>()

    /** Counts icons that arrived by themselves, for the open apps list. */
    val iconsFound: StateFlow<Int> get() = mutableIconsFound
    private val mutableIconsFound = MutableStateFlow(0)

    /**
     * A site saved while it couldn't be reached gets its icon with the
     * next start, tried at most once a minute. [replace]: it has the icon
     * of the address it had before.
     */
    fun fetchMissingIcon(context: Context, inst: Installation, entry: LauncherEntry, replace: Boolean = false) {
        val web = entry.web ?: return
        if (!replace && (entry.icon.isNotEmpty() || entry.iconFile.isNotEmpty())) return
        val now = SystemClock.elapsedRealtime()
        val last = looked.put("${inst.id}/${entry.id} ${web.address(onVpn(context, inst.id))}", now)
        if (!replace && last != null && now - last < RETRY_MS) return
        scope.launch {
            val found = runCatching { look(context, inst.id, web) }.getOrNull() ?: return@launch
            val icon = found.icon ?: return@launch
            runCatching {
                LauncherStore(context).update(inst.id, icon to iconSlug(web)) { store, file ->
                    val fields = store.shortcuts[entry.id]
                    val site = fields?.web
                    // Changed or deleted meanwhile.
                    if (site?.url != web.url || fields.icon != null) return@update null
                    if (fields.iconFile != null && !(replace && site.siteIcon)) return@update null
                    // Saved before the site had told its name: it is still the host's.
                    val name = found.name?.takeIf { fields.name == WebApp.nameFor(web.url) } ?: fields.name
                    store.withShortcut(entry.id, fields.copy(name = name, iconFile = file, web = site.copy(siteIcon = true)))
                } ?: return@launch
                mutableIconsFound.value++
                refreshPin(context, inst, entry.id)
            }.onFailure { Log.w(TAG, "icon of ${entry.id}: $it") }
        }
    }

    fun iconSlug(web: WebApp): String = Installation.slugifyLabel(WebApp.nameFor(web.url)) ?: "site"

    /** Gives [id]'s icon on Android's home screen, if there is one, the entry's icon. Blocking. */
    fun refreshPin(context: Context, inst: Installation, id: String) {
        val pin = EntryShortcuts.pinned(context, inst.id, id) ?: return
        val entry = LauncherEntry.Builtin.fromId(id)?.let { LauncherEntry.builtinIn(context, inst, it) }
            ?: LauncherEntry.find(context, inst, id) ?: return
        EntryShortcuts.requestPin(context, inst, entry, pin)
    }
}
