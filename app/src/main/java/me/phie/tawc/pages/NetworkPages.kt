package me.phie.tawc.pages

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import me.phie.tawc.R
import me.phie.tawc.install.Distros
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.QuickButton
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.checkRow
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.quickRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.ui.type
import me.phie.tawc.zerotier.ZeroTier
import me.phie.tawc.zerotier.ZtNetwork
import me.phie.tawc.zerotier.ZtWifi
import me.phie.tawc.zerotier.ZtWifiUnknown

/** How [n] is doing, in words. */
internal fun Context.networkState(st: ZeroTier.State, n: ZtNetwork): String {
    val node = st.node.networks[n.id]
    val connected = n.id in st.inTunnel
    val wanted = n.id in st.wanted
    val down = st.exitDown[n.id]
    return when {
        wanted && n.id in st.wifiOff -> getString(R.string.zt_state_wifi_off, st.wifiOff[n.id])
        connected && down != null -> getString(R.string.zt_state_exit_down, java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(down)))
        connected && n.id in st.shared && n.id in st.routeAll -> getString(R.string.zt_state_shared_all)
        connected && n.id in st.shared -> getString(R.string.zt_state_shared)
        connected && n.id in st.routeAll -> getString(R.string.zt_state_all_traffic)
        connected -> getString(R.string.zt_state_connected)
        st.problems[n.id] != null -> st.problems.getValue(n.id)
        node?.status == "ACCESS_DENIED" -> getString(R.string.zt_state_not_authorized, st.node.address)
        node?.status == "NOT_FOUND" -> getString(R.string.zt_state_not_found)
        wanted -> getString(R.string.zt_state_connecting)
        node?.status == "OK" -> getString(R.string.zt_state_ready)
        st.node.running -> getString(R.string.zt_state_contacting)
        else -> getString(R.string.zt_state_not_connected)
    }
}

/** Networks of the device, or which of them one distro uses (notes/zerotier.md). */
class NetworksPage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private lateinit var scroll: PageColumn
    private val body by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }
    private var shown: Any? = null

    override fun create(): View {
        scroll = column()
        val name = if (distro.isEmpty()) null else Distros.now(context).firstOrNull { it.id == distro }?.let { DistroRegistry.displayLabel(it) }
        scroll.add(topBar(str(R.string.set_networks), name ?: str(R.string.zt_title)))
        scroll.add(context.subtitle(if (name == null) str(R.string.networks_sub) else str(R.string.networks_sub_distro, name)))
        scroll.add(body)
        follow(ZeroTier.state) { render(it) }
        return scroll
    }

    override fun onShow() {
        ZeroTier.onScreen(true)
        render(ZeroTier.state.value)
    }

    override fun onHide() = ZeroTier.onScreen(false)

    private fun render(st: ZeroTier.State) {
        val names = Distros.now(context).associate { it.id to DistroRegistry.displayLabel(it) }
        val now = listOf(st, names, ZtWifi.blocker(context))
        if (now == shown) return
        shown = now
        body.removeAllViews()
        if (st.networks.any { it.offOnWifi.isNotEmpty() }) wifiWarning(this)?.let { body.addView(it) }
        if (st.networks.isEmpty()) {
            body.addView(context.note(str(R.string.networks_none)).apply { setPadding(dp(6), dp(10), dp(6), dp(4)) })
        } else {
            body.addView(context.group(*st.networks.map { n ->
                if (distro.isEmpty()) {
                    context.row(
                        n.label, context.networkState(st, n), R.drawable.sym_vpn_lock,
                        value = n.distros.mapNotNull { names[it] }.let { if (it.size > 2) str(R.string.networks_used_by, it.size) else it.joinToString(", ") }, go = true,
                    ) { open(Route(Route.Kind.NETWORK, n.id)) }
                } else {
                    lateinit var row: Row
                    row = context.switchRow(n.label, if (n.routeAll) str(R.string.networks_all_traffic) else context.networkState(st, n), R.drawable.sym_vpn_lock, distro in n.distros) { on ->
                        if (!link(n.id, distro, names[distro].orEmpty(), on)) row.checked = !on
                    }
                    row
                }
            }.toTypedArray()))
        }
        body.addView(context.label(""))
        if (distro.isNotEmpty()) {
            body.addView(context.group(context.row(str(R.string.networks_all), str(R.string.networks_all_detail), R.drawable.sym_settings, go = true) { open(Route(Route.Kind.NETWORKS)) }))
            return
        }
        val address = st.node.address
        val status = when {
            st.nodeError != null -> str(R.string.zt_err_node, st.nodeError)
            !st.node.running -> str(R.string.zt_node_starting)
            st.node.online -> str(R.string.zt_node_online)
            else -> str(R.string.zt_node_offline)
        }
        body.addView(
            context.group(
                context.row(str(R.string.networks_add), icon = R.drawable.sym_add) { add() },
                context.row(
                    str(R.string.networks_device), if (address.isEmpty()) status else str(R.string.zt_node_line, address, status), R.drawable.sym_smartphone,
                ) {
                    if (address.isEmpty()) return@row
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("ZeroTier node", address))
                    Toast.makeText(context, R.string.zt_copied, Toast.LENGTH_SHORT).show()
                },
                context.row(str(R.string.zt_history_title), icon = R.drawable.sym_history, go = true) { open(Route(Route.Kind.NETWORK_HISTORY)) },
            ),
        )
        body.addView(context.note(str(R.string.zt_node_hint)).apply { setPadding(dp(6), dp(10), dp(6), 0) })
    }

    private fun add() {
        context.type(
            str(R.string.networks_add), str(R.string.networks_add_text), "", str(R.string.zt_add_hint),
            check = { if (ZeroTier.addNetwork(it)) null else str(R.string.zt_add_invalid) },
        ) { open(Route(Route.Kind.NETWORK, it.trim().lowercase())) }
    }

    /** A distro starts or stops using a network. False: it can't. */
    private fun link(net: String, id: String, name: String, on: Boolean): Boolean = linkNetwork(context, net, id, name, on)
}

/** Only one network at a time can carry everything a distro sends. */
private fun linkNetwork(context: Context, net: String, id: String, name: String, on: Boolean): Boolean {
    val now = ZeroTier.state.value.networks.find { it.id == net } ?: return false
    val other = if (on && now.routeAll) ZeroTier.otherRouteAllFor(id, net) else null
    if (other != null) {
        Toast.makeText(context, context.getString(R.string.zt_one_route_all, name, other.label), Toast.LENGTH_LONG).show()
        return false
    }
    ZeroTier.updateNetwork(now.copy(distros = if (on) now.distros + id else now.distros - id))
    return true
}

/** Why the Wi-Fi lists don't work now, or null. */
private fun Context.wifiBlocked(): String? = when (ZtWifi.blocker(this)) {
    ZtWifiUnknown.NO_PERMISSION -> getString(R.string.zt_wifi_warn_permission)
    ZtWifiUnknown.LOCATION_OFF -> getString(R.string.zt_wifi_warn_location)
    else -> null
}

private fun wifiWarning(page: Page): View? {
    val context = page.activity
    val text = context.wifiBlocked() ?: return null
    val permission = ZtWifi.blocker(context) == ZtWifiUnknown.NO_PERMISSION
    return context.card(TextView(context).apply {
        setText(R.string.zt_wifi_warn_title)
        look(16f, look.ink, 600)
    }, context.note(text)).apply {
        addView(
            context.button(context.getString(if (permission) R.string.zt_wifi_allow else R.string.zt_wifi_location_on), small = true) {
                context.zerotierLocation.fix { ZeroTier.checkWifi() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = context.dp(10) },
        )
        (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = context.dp(12)
    }
}

/** One network: its state, who uses it and how (notes/zerotier.md). */
class NetworkPage(host: PageHost, route: Route) : Page(host, route) {
    private val id = route.a
    private lateinit var scroll: PageColumn
    private var shown: Any? = null

    /** Waiting for Android's question whether TAWC may be a VPN. */
    private var resolve = false
    private val consent = asks("vpn", ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) ZeroTier.connect(listOf(id), manual = true, resolve = resolve)
        else Toast.makeText(context, R.string.zt_err_permission, Toast.LENGTH_LONG).show()
    }

    override fun create(): View {
        scroll = column()
        follow(ZeroTier.state) { render(it) }
        return scroll
    }

    override fun onShow() {
        ZeroTier.onScreen(true)
        render(ZeroTier.state.value)
    }

    override fun onHide() = ZeroTier.onScreen(false)

    private fun change(to: (ZtNetwork) -> ZtNetwork) {
        ZeroTier.state.value.networks.find { it.id == id }?.let { ZeroTier.updateNetwork(to(it)) }
    }

    private fun render(st: ZeroTier.State) {
        val n = st.networks.find { it.id == id }
        if (n == null) {
            scroll.post { host.drop(route) }
            return
        }
        val distros = Distros.now(context).map { it.id to DistroRegistry.displayLabel(it) }
        val now = listOf(st, distros, ZtWifi.blocker(context))
        if (now == shown) return
        shown = now
        scroll.column.removeAllViews()
        scroll.add(topBar(n.label, if (n.name.isEmpty()) str(R.string.zt_title) else n.id))
        val wanted = n.id in st.wanted
        val here = st.wifiMatched[n.id]
        scroll.add(context.card(TextView(context).apply {
            text = context.networkState(st, n)
            look(17f, look.ink, 600)
        }).apply {
            when {
                here == null -> {}
                !wanted -> addView(context.note(str(R.string.zt_wifi_here_off, here)))
                n.id in st.overrides -> addView(context.note(str(R.string.zt_wifi_here_override, here)))
            }
            st.node.networks[n.id]?.addresses?.takeIf { it.isNotEmpty() }?.let {
                addView(context.note(str(R.string.zt_addresses, it.joinToString())).apply { setTextIsSelectable(true) })
            }
        }, 10)
        val off = wanted && n.id in st.wifiOff
        if (!wanted || off) scroll.add(context.button(str(if (off) R.string.zt_connect_anyway else R.string.zt_connect), ButtonKind.MAIN) { connect() }, 10)
        if (wanted) scroll.add(context.button(str(R.string.zt_disconnect)) { confirmDisconnect(n) }, 10)

        scroll.add(context.label(str(R.string.networks_distros)))
        if (distros.isEmpty()) scroll.add(context.note(str(R.string.zt_no_distros)))
        scroll.add(context.group(*distros.map { (distro, name) ->
            lateinit var row: Row
            row = context.checkRow(name, null, distro in n.distros) { on -> if (!linkNetwork(context, id, distro, name, on)) row.checked = !on }
            row
        }.toTypedArray()))

        scroll.add(context.label(str(R.string.networks_how)))
        lateinit var all: Row
        all = context.switchRow(str(R.string.networks_route_all), str(R.string.zt_route_all_hint), on = n.routeAll) { on ->
            val cur = ZeroTier.state.value.networks.find { it.id == id } ?: return@switchRow
            val clash = if (on) cur.distros.firstNotNullOfOrNull { d -> ZeroTier.otherRouteAllFor(d, cur.id)?.let { d to it } } else null
            if (clash == null) return@switchRow change { it.copy(routeAll = on) }
            all.checked = false
            val name = distros.firstOrNull { it.first == clash.first }?.second ?: clash.first
            Toast.makeText(context, str(R.string.zt_one_route_all, name, clash.second.label), Toast.LENGTH_LONG).show()
        }
        scroll.add(
            context.group(
                all,
                context.switchRow(str(R.string.networks_block_ando), str(R.string.zt_block_ando_hint), on = n.blockAndo) { on -> change { it.copy(blockAndo = on) } }.takeIf { n.routeAll },
                context.switchRow(str(R.string.zt_share), str(R.string.zt_share_hint), on = n.share) { on -> change { it.copy(share = on) } },
                context.switchRow(str(R.string.zt_auto_disconnect), on = n.autoDisconnect) { on -> change { it.copy(autoDisconnect = on) } },
            ),
        )
        if (wanted && (n.routeAll != (n.id in st.routeAll) || n.share != (n.id in st.shared))) {
            scroll.add(context.note(str(R.string.zt_applies_next), context.look.warn).apply { setPadding(dp(6), dp(8), dp(6), 0) })
        }

        scroll.add(context.label(str(R.string.networks_wifi)))
        if (n.offOnWifi.isNotEmpty()) wifiWarning(this)?.let { scroll.add(it) }
        val wifi = RowGroup(context)
        for (name in n.offOnWifi) {
            wifi.add(context.row(name).trailing(context.iconButton(R.drawable.sym_close, str(R.string.zt_wifi_remove, name)) {
                val key = ZtNetwork.wifiKey(name)
                change { cur -> cur.copy(offOnWifi = cur.offOnWifi.filterNot { ZtNetwork.wifiKey(it) == key }) }
            }))
        }
        wifi.add(context.row(str(R.string.zt_wifi_add), icon = R.drawable.sym_add) { activity.zerotierLocation.ask { addWifi() } })
        scroll.add(wifi)
        scroll.add(context.note(str(R.string.zt_wifi_hint)).apply { setPadding(dp(6), dp(8), dp(6), 0) })

        scroll.add(context.label(""))
        scroll.add(context.group(context.row(str(R.string.networks_remove), icon = R.drawable.sym_delete, danger = true) { confirmRemove(n) }))
    }

    /** With the location permission it can offer the name of this one. */
    private fun addWifi() {
        val net = ZeroTier.state.value.networks.find { it.id == id } ?: return
        val current = ZeroTier.state.value.wifi.names.firstOrNull { net.wifiMatch(listOf(it)) == null }
        context.type(
            str(R.string.zt_wifi_add_title, net.label),
            listOfNotNull(str(R.string.zt_wifi_add_message, net.label), context.wifiBlocked()).joinToString("\n\n"),
            current.orEmpty(), str(R.string.zt_wifi_add_field),
            check = { if (ZtNetwork.cleanWifiName(it) == null) str(R.string.zt_wifi_add_invalid) else null },
        ) { typed ->
            val name = ZtNetwork.cleanWifiName(typed) ?: return@type
            change { it.withWifi(name) }
            if (context.wifiBlocked() != null) activity.zerotierLocation.fix { ZeroTier.checkWifi() }
        }
    }

    /** Asks first when other connected networks are in the way. */
    private fun connect() {
        val c = ZeroTier.conflictsFor(listOf(id)) ?: return withConsent(false)
        val blocking = c.networks.joinToString { it.label }
        var message = str(R.string.zt_conflict_connect, ZeroTier.label(id), blocking)
        if (c.distros.isNotEmpty()) message += " " + str(R.string.zt_conflict_shutdown, c.distros.joinToString())
        context.ask(str(R.string.zt_conflict_title), message, str(R.string.zt_conflict_go, blocking)) { withConsent(true) }
    }

    private fun withConsent(resolve: Boolean) {
        val prepare = VpnService.prepare(context) ?: return ZeroTier.connect(listOf(id), manual = true, resolve = resolve)
        this.resolve = resolve
        consent.launch(prepare)
    }

    /** Route-all distros don't outlive their network: say what closes. */
    private fun closes(n: ZtNetwork): String? =
        ZeroTier.shutDownLabels(n.id).takeIf { it.isNotEmpty() }?.let { str(R.string.zt_shutdown_warning, it.joinToString(", ")) }

    private fun confirmDisconnect(n: ZtNetwork) {
        context.ask(str(R.string.zt_disconnect_title, n.label), closes(n) ?: str(R.string.zt_disconnect_message), str(R.string.zt_disconnect), danger = closes(n) != null) {
            ZeroTier.disconnect(n.id, str(R.string.zt_why_manual))
        }
    }

    private fun confirmRemove(n: ZtNetwork) {
        context.ask(str(R.string.zt_remove_title, n.label), listOfNotNull(str(R.string.zt_remove_message), closes(n)).joinToString("\n\n"), str(R.string.zt_remove), danger = true) {
            ZeroTier.removeNetwork(n.id)
        }
    }
}

/** When networks came and went. */
class NetworkHistoryPage(host: PageHost, route: Route) : Page(host, route) {
    private val list by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }

    override fun create(): View = column().also {
        it.add(topBar(str(R.string.zt_history_title), str(R.string.set_networks)))
        it.add(list, 8)
        follow(ZeroTier.state) { show() }
    }

    override fun onShow() = show()

    private fun show() {
        list.removeAllViews()
        val entries = ZeroTier.history.entries().take(SHOWN)
        if (entries.isEmpty()) list.addView(context.note(str(R.string.zt_history_empty)))
        for (e in entries) list.addView(context.note(e.formatted()).apply {
            setTextIsSelectable(true)
            setPadding(dp(6), dp(5), dp(6), dp(5))
        })
    }

    private companion object {
        const val SHOWN = 100
    }
}
