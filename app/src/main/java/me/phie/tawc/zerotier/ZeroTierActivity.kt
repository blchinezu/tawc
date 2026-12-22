package me.phie.tawc.zerotier

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.destructiveButton
import me.phie.tawc.ui.plainIconButton
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp

/**
 * Settings → ZeroTier: TAWC's node ID, the networks (add, link distros,
 * connect by hand, Wi-Fi lists, remove) and the history. See notes/zerotier.md.
 * While open, the node runs and every configured network is joined, so
 * authorization in ZeroTier Central shows up here.
 */
class ZeroTierActivity : AppCompatActivity() {

    private lateinit var body: LinearLayout
    private var uiJob: Job? = null
    private var shown: ZeroTier.State? = null
    /** The network waiting for Android's VPN permission. */
    private var connecting: String? = null
    private var connectingResolve = false

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = connecting
        connecting = null
        if (id != null && result.resultCode == Activity.RESULT_OK) {
            ZeroTier.connect(listOf(id), manual = true, resolve = connectingResolve)
        } else if (id != null) {
            Toast.makeText(this, R.string.zt_err_permission, Toast.LENGTH_LONG).show()
        }
    }

    /** Runs after the location dialog, whatever the answer. */
    private var afterLocation: (() -> Unit)? = null

    private val locationAsk = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ZeroTier.checkWifi()
        rerender()
        afterLocation?.invoke()
        afterLocation = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scaffold = buildChildScreen(getString(R.string.zt_title))
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val maxWidth = dp(MAX_WIDTH_DP)
        val width = if (resources.displayMetrics.widthPixels > maxWidth) maxWidth else MATCH_PARENT
        scaffold.content.addView(
            ScrollView(this).apply {
                addView(
                    FrameLayout(this@ZeroTierActivity).apply {
                        addView(column, FrameLayout.LayoutParams(width, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
                )
            },
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
        )
        val pad = dp(16)
        column.setPadding(pad, pad, pad, pad)
        column.addView(addRow(), verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12)))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(body, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        setContentView(scaffold.root)
    }

    override fun onStart() {
        super.onStart()
        ZeroTier.acquireUi()
        uiJob = lifecycleScope.launch { ZeroTier.state.collect { render(it) } }
    }

    override fun onResume() {
        super.onResume()
        // The location permission or switch may have changed meanwhile.
        rerender()
    }

    private fun rerender() {
        shown = null
        render(ZeroTier.state.value)
    }

    override fun onStop() {
        uiJob?.cancel()
        uiJob = null
        ZeroTier.releaseUi()
        super.onStop()
    }

    private fun addRow(): LinearLayout {
        val field = EditText(this).apply {
            hint = getString(R.string.zt_add_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = Typeface.MONOSPACE
            isSingleLine = true
        }
        val add = primaryButton(getString(R.string.zt_add)) {
            if (ZeroTier.addNetwork(field.text.toString())) {
                field.setText("")
            } else {
                Toast.makeText(this, R.string.zt_add_invalid, Toast.LENGTH_LONG).show()
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(field, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(add, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }
    }

    private fun render(st: ZeroTier.State) {
        if (st == shown) return
        shown = st
        body.removeAllViews()
        body.addView(nodeCard(st), verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12)))
        if (st.networks.any { it.offOnWifi.isNotEmpty() }) {
            ZtWifi.blocker(this)?.let { body.addView(wifiWarningCard(it), verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12))) }
        }
        if (st.networks.isEmpty()) {
            body.addView(secondary(getString(R.string.zt_no_networks)), verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12)))
        }
        val installs = InstallationStore(this).list()
        for (n in st.networks) {
            body.addView(networkCard(st, n, installs.map { it.id to DistroRegistry.displayLabel(it) }), verticalLp(MATCH_PARENT, WRAP_CONTENT, dp(12)))
        }
        body.addView(historyCard(), verticalLp(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun card(build: LinearLayout.() -> Unit) = tawcCard().apply {
        addView(
            LinearLayout(this@ZeroTierActivity).apply {
                orientation = LinearLayout.VERTICAL
                val p = dp(16)
                setPadding(p, p, p, p)
                build()
            },
        )
    }

    private fun nodeCard(st: ZeroTier.State) = card {
        addView(title(getString(R.string.zt_node_title)))
        val address = st.node.address
        val status = when {
            st.nodeError != null -> getString(R.string.zt_err_node, st.nodeError)
            !st.node.running -> getString(R.string.zt_node_starting)
            st.node.online -> getString(R.string.zt_node_online)
            else -> getString(R.string.zt_node_offline)
        }
        addView(text(if (address.isEmpty()) status else getString(R.string.zt_node_line, address, status)).apply {
            setTextIsSelectable(true)
        })
        if (address.isNotEmpty()) {
            addView(tonalButton(getString(R.string.zt_copy_node)) {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("ZeroTier node", address))
                Toast.makeText(this@ZeroTierActivity, R.string.zt_copied, Toast.LENGTH_SHORT).show()
            }, verticalLp(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
        }
        addView(secondary(getString(R.string.zt_node_hint)), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
    }

    private fun networkCard(st: ZeroTier.State, n: ZtNetwork, distros: List<Pair<String, String>>) = card {
        addView(title(n.label))
        if (n.name.isNotEmpty()) addView(secondary(n.id).apply { typeface = Typeface.MONOSPACE })
        val node = st.node.networks[n.id]
        val connected = n.id in st.inTunnel
        val wanted = n.id in st.wanted
        val down = st.exitDown[n.id]
        val state = when {
            wanted && n.id in st.wifiOff -> getString(R.string.zt_state_wifi_off, st.wifiOff[n.id])
            connected && down != null -> getString(R.string.zt_state_exit_down, java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(down)))
            connected && n.id in st.shared && n.id in st.routeAll -> getString(R.string.zt_state_shared_all)
            connected && n.id in st.shared -> getString(R.string.zt_state_shared)
            connected && n.id in st.routeAll -> getString(R.string.zt_state_all_traffic)
            connected -> getString(R.string.zt_state_connected)
            st.problems[n.id] != null -> st.problems[n.id]!!
            node?.status == "ACCESS_DENIED" -> getString(R.string.zt_state_not_authorized, st.node.address)
            node?.status == "NOT_FOUND" -> getString(R.string.zt_state_not_found)
            wanted -> getString(R.string.zt_state_connecting)
            node?.status == "OK" -> getString(R.string.zt_state_ready)
            st.node.running -> getString(R.string.zt_state_contacting)
            else -> getString(R.string.zt_state_not_connected)
        }
        addView(text(state), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(4) })
        st.wifiMatched[n.id]?.let { here ->
            when {
                !wanted -> addView(secondary(getString(R.string.zt_wifi_here_off, here)))
                n.id in st.overrides -> addView(secondary(getString(R.string.zt_wifi_here_override, here)))
            }
        }
        node?.addresses?.takeIf { it.isNotEmpty() }?.let { addrs ->
            addView(secondary(getString(R.string.zt_addresses, addrs.joinToString())).apply { setTextIsSelectable(true) })
        }

        addView(secondary(getString(R.string.zt_linked_distros)), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(12) })
        if (distros.isEmpty()) addView(secondary(getString(R.string.zt_no_distros)))
        for ((id, label) in distros) {
            addView(CheckBox(this@ZeroTierActivity).apply {
                text = label
                isChecked = id in n.distros
                setOnCheckedChangeListener { box, on ->
                    val cur = ZeroTier.state.value.networks.find { it.id == n.id } ?: return@setOnCheckedChangeListener
                    val other = if (on && cur.routeAll) ZeroTier.otherRouteAllFor(id, cur.id) else null
                    if (other != null) {
                        box.isChecked = false
                        Toast.makeText(this@ZeroTierActivity, getString(R.string.zt_one_route_all, label, other.label), Toast.LENGTH_LONG).show()
                        return@setOnCheckedChangeListener
                    }
                    ZeroTier.updateNetwork(cur.copy(distros = if (on) cur.distros + id else cur.distros - id))
                }
            })
        }
        addView(MaterialSwitch(this@ZeroTierActivity).apply {
            text = getString(R.string.zt_route_all)
            isChecked = n.routeAll
            setOnCheckedChangeListener { sw, on ->
                val cur = ZeroTier.state.value.networks.find { it.id == n.id } ?: return@setOnCheckedChangeListener
                val clash = if (on) cur.distros.firstNotNullOfOrNull { d -> ZeroTier.otherRouteAllFor(d, cur.id)?.let { d to it } } else null
                if (clash != null) {
                    sw.isChecked = false
                    val name = distros.firstOrNull { it.first == clash.first }?.second ?: clash.first
                    Toast.makeText(this@ZeroTierActivity, getString(R.string.zt_one_route_all, name, clash.second.label), Toast.LENGTH_LONG).show()
                    return@setOnCheckedChangeListener
                }
                ZeroTier.updateNetwork(cur.copy(routeAll = on))
            }
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
        addView(secondary(getString(R.string.zt_route_all_hint)))
        if (n.routeAll) {
            addView(MaterialSwitch(this@ZeroTierActivity).apply {
                text = getString(R.string.zt_block_ando)
                isChecked = n.blockAndo
                setOnCheckedChangeListener { _, on ->
                    val cur = ZeroTier.state.value.networks.find { it.id == n.id } ?: return@setOnCheckedChangeListener
                    ZeroTier.updateNetwork(cur.copy(blockAndo = on))
                }
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
            addView(secondary(getString(R.string.zt_block_ando_hint)))
        }
        addView(MaterialSwitch(this@ZeroTierActivity).apply {
            text = getString(R.string.zt_share)
            isChecked = n.share
            setOnCheckedChangeListener { _, on ->
                val cur = ZeroTier.state.value.networks.find { it.id == n.id } ?: return@setOnCheckedChangeListener
                ZeroTier.updateNetwork(cur.copy(share = on))
            }
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
        addView(secondary(getString(R.string.zt_share_hint)))
        if (wanted && (n.routeAll != (n.id in st.routeAll) || n.share != (n.id in st.shared))) {
            addView(secondary(getString(R.string.zt_applies_next)), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(4) })
        }
        addView(MaterialSwitch(this@ZeroTierActivity).apply {
            text = getString(R.string.zt_auto_disconnect)
            isChecked = n.autoDisconnect
            setOnCheckedChangeListener { _, on ->
                val cur = ZeroTier.state.value.networks.find { it.id == n.id } ?: return@setOnCheckedChangeListener
                ZeroTier.updateNetwork(cur.copy(autoDisconnect = on))
            }
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })

        addView(secondary(getString(R.string.zt_wifi_title)), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(12) })
        if (n.offOnWifi.isEmpty()) addView(secondary(getString(R.string.zt_wifi_none)))
        for (name in n.offOnWifi) addView(wifiRow(n.id, name), verticalLp(MATCH_PARENT, WRAP_CONTENT))
        addView(tonalButton(getString(R.string.zt_wifi_add)) { addWifi(n.id) }, verticalLp(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = dp(4) })
        addView(secondary(getString(R.string.zt_wifi_hint)), verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(4) })

        if (wanted && n.id in st.wifiOff) {
            addView(primaryButton(getString(R.string.zt_connect_anyway)) { connectByHand(n.id) }, verticalLp(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = dp(12) })
        }
        val buttons = LinearLayout(this@ZeroTierActivity).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(
            if (wanted) {
                tonalButton(getString(R.string.zt_disconnect)) { confirmDisconnect(n) }
            } else {
                primaryButton(getString(R.string.zt_connect)) { connectByHand(n.id) }
            },
        )
        buttons.addView(
            destructiveButton(getString(R.string.zt_remove)) { confirmRemove(n) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) },
        )
        addView(buttons, verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(12) })
    }

    private fun wifiRow(id: String, name: String) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text(name), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(plainIconButton(R.drawable.ic_close, getString(R.string.zt_wifi_remove, name)) {
            val cur = ZeroTier.state.value.networks.find { it.id == id } ?: return@plainIconButton
            val key = ZtNetwork.wifiKey(name)
            ZeroTier.updateNetwork(cur.copy(offOnWifi = cur.offOnWifi.filterNot { ZtNetwork.wifiKey(it) == key }))
        })
    }

    /** Asks for location first (once), so the field can offer the current Wi-Fi. */
    private fun addWifi(id: String) {
        if (ZtWifi.blocker(this) == ZtWifiUnknown.NO_PERMISSION && !askedLocation()) return askLocation { showAddWifi(id) }
        ZeroTier.checkWifi()
        showAddWifi(id)
    }

    private fun showAddWifi(id: String) {
        val net = ZeroTier.state.value.networks.find { it.id == id } ?: return
        val current = ZeroTier.state.value.wifi.names.firstOrNull { net.wifiMatch(listOf(it)) == null }
        val field = EditText(this).apply {
            hint = getString(R.string.zt_wifi_add_field)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            setText(current.orEmpty())
            selectAll()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(field)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.zt_wifi_add_title, net.label))
            .setMessage(getString(R.string.zt_wifi_add_message, net.label))
            .setView(box)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.zt_add) { _, _ ->
                val name = ZtNetwork.cleanWifiName(field.text.toString())
                val cur = ZeroTier.state.value.networks.find { it.id == id }
                if (name == null) {
                    Toast.makeText(this, R.string.zt_wifi_add_invalid, Toast.LENGTH_LONG).show()
                } else if (cur != null) {
                    ZeroTier.updateNetwork(cur.withWifi(name))
                }
            }
            .show()
    }

    private fun wifiWarningCard(why: ZtWifiUnknown) = card {
        addView(title(getString(R.string.zt_wifi_warn_title)))
        val permission = why == ZtWifiUnknown.NO_PERMISSION
        addView(
            text(getString(if (permission) R.string.zt_wifi_warn_permission else R.string.zt_wifi_warn_location)),
            verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(4) },
        )
        addView(tonalButton(getString(if (permission) R.string.zt_wifi_allow else R.string.zt_wifi_location_on)) {
            if (permission) {
                askLocation(null)
            } else {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
        }, verticalLp(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
    }

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun askedLocation() = prefs().getBoolean(KEY_ASKED_LOCATION, false)

    /** Android's dialog; once refused for good, the app's settings page instead. */
    private fun askLocation(then: (() -> Unit)?) {
        if (askedLocation() && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            return
        }
        prefs().edit().putBoolean(KEY_ASKED_LOCATION, true).apply()
        afterLocation = then
        locationAsk.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun historyCard() = card {
        addView(title(getString(R.string.zt_history_title)))
        val entries = ZeroTier.history.entries().take(HISTORY_SHOWN)
        if (entries.isEmpty()) addView(secondary(getString(R.string.zt_history_empty)))
        for (e in entries) addView(secondary(e.formatted()).apply { setTextIsSelectable(true) })
    }

    /** Asks first when other connected networks are in the way. */
    private fun connectByHand(id: String) {
        val c = ZeroTier.conflictsFor(listOf(id)) ?: return withConsent(id, resolve = false)
        val blocking = c.networks.joinToString { it.label }
        var message = getString(R.string.zt_conflict_connect, ZeroTier.label(id), blocking)
        if (c.distros.isNotEmpty()) message += " " + getString(R.string.zt_conflict_shutdown, c.distros.joinToString())
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_conflict_title)
            .setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(getString(R.string.zt_conflict_go, blocking)) { _, _ -> withConsent(id, resolve = true) }
            .show()
    }

    private fun withConsent(id: String, resolve: Boolean) {
        val prepare = VpnService.prepare(this)
        if (prepare == null) {
            ZeroTier.connect(listOf(id), manual = true, resolve = resolve)
        } else {
            connecting = id
            connectingResolve = resolve
            consent.launch(prepare)
        }
    }

    /** Route-all distros don't outlive their network: say what closes. Null when nothing does. */
    private fun shutDownWarning(n: ZtNetwork): String? =
        ZeroTier.shutDownLabels(n.id).takeIf { it.isNotEmpty() }
            ?.let { getString(R.string.zt_shutdown_warning, it.joinToString(", ")) }

    private fun confirmDisconnect(n: ZtNetwork) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.zt_disconnect_title, n.label))
            .setMessage(shutDownWarning(n) ?: getString(R.string.zt_disconnect_message))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.zt_disconnect) { _, _ -> ZeroTier.disconnect(n.id, getString(R.string.zt_why_manual)) }
            .show()
    }

    private fun confirmRemove(n: ZtNetwork) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.zt_remove_title, n.label))
            .setMessage(listOfNotNull(getString(R.string.zt_remove_message), shutDownWarning(n)).joinToString("\n\n"))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.zt_remove) { _, _ -> ZeroTier.removeNetwork(n.id) }
            .show()
    }

    private fun title(s: String) = TextView(this).apply {
        text = s
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun text(s: String) = TextView(this).apply {
        text = s
        textSize = 14f
    }

    private fun secondary(s: String) = text(s).apply {
        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val MAX_WIDTH_DP = 600
        private const val HISTORY_SHOWN = 50
        private const val PREFS = "zerotier_ui"
        private const val KEY_ASKED_LOCATION = "asked_location"

        fun intent(context: Context) = Intent(context, ZeroTierActivity::class.java)
    }
}
