package me.phie.tawc.zerotier

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.phie.tawc.R

/**
 * The start gate's screen ([ZtGate.runWhenConnected]): a dialog over the
 * launching screen (or a home screen shortcut) that connects a distro's
 * ZeroTier networks, asking for Android's VPN permission when needed and
 * what to do when a network has a Wi-Fi list but the Wi-Fi's name can't be
 * seen, then runs the waiting start. On failure it says why and the start is
 * dropped.
 */
class ZtConnectActivity : AppCompatActivity() {

    private var token = 0
    private lateinit var distroId: String
    private var dialog: AlertDialog? = null
    private var job: Job? = null
    private var done = false

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) checkWifi() else fail(getString(R.string.zt_err_permission))
    }

    private val location = ZtLocationAsk(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        distroId = intent.getStringExtra(EXTRA_DISTRO) ?: run { finish(); return }
        token = intent.getIntExtra(EXTRA_TOKEN, 0)
        showConnecting()
        val prepare = VpnService.prepare(this)
        if (prepare != null) consent.launch(prepare) else checkWifi()
    }

    /** Connects, unless a Wi-Fi list may say otherwise and only the user can tell. */
    private fun checkWifi() {
        if (ZeroTier.networksFor(distroId).none { it.offOnWifi.isNotEmpty() }) return connect()
        job = lifecycleScope.launch {
            ZeroTier.settleWifi()
            val unsure = ZeroTier.state.value.unsureFor(distroId)
            if (unsure.isEmpty()) connect() else askWifi(unsure)
        }
    }

    private fun askWifi(unsure: List<ZtNetwork>) {
        val permission = ZeroTier.state.value.wifi.unknown == ZtWifiUnknown.NO_PERMISSION
        val names = unsure.joinToString { it.label }
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_wifi_ask_title)
            .setMessage(getString(if (permission) R.string.zt_wifi_ask_permission else R.string.zt_wifi_ask_location, names))
            .setNeutralButton(R.string.action_cancel) { _, _ -> cancel() }
            .setNegativeButton(R.string.zt_connect_anyway) { _, _ ->
                showConnecting()
                connect()
            }
            .setPositiveButton(if (permission) R.string.zt_wifi_allow else R.string.zt_wifi_location_on) { _, _ ->
                // Looks again after: connects, stays off, or asks again.
                location.fix {
                    showConnecting()
                    checkWifi()
                }
            }
            .setOnCancelListener { cancel() }
            .show()
    }

    /** Connects, after asking when other networks are in the way. */
    private fun connect() {
        val ids = ZeroTier.networksFor(distroId).map { it.id }
        ZeroTier.clashAmong(ids)?.let { (a, b) ->
            return fail(getString(R.string.zt_err_clash_own, a.label, b.label))
        }
        val c = ZeroTier.conflictsFor(ids) ?: return connect(ids, resolve = false)
        val needs = ZeroTier.networksFor(distroId).filter { it.id !in ZeroTier.state.value.wanted }.joinToString { it.label }
        val blocking = c.networks.joinToString { it.label }
        var message = getString(R.string.zt_conflict_start, distroLabel(), needs, blocking)
        if (c.distros.isNotEmpty()) message += " " + getString(R.string.zt_conflict_shutdown, c.distros.joinToString())
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_conflict_title)
            .setMessage(message)
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancel() }
            .setPositiveButton(getString(R.string.zt_conflict_go, blocking)) { _, _ ->
                showConnecting()
                connect(ids, resolve = true)
            }
            .setOnCancelListener { cancel() }
            .show()
    }

    private fun distroLabel(): String =
        me.phie.tawc.install.InstallationStore(this).load(distroId)
            ?.let { me.phie.tawc.install.distro.DistroRegistry.displayLabel(it) } ?: distroId

    private fun showConnecting() {
        val names = ZeroTier.networksFor(distroId).joinToString { it.label }
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_connecting_title)
            .setMessage(getString(R.string.zt_connecting_message, names))
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()
    }

    private fun connect(ids: List<String>, resolve: Boolean) {
        ZeroTier.connect(ids, manual = false, resolve = resolve)
        job = lifecycleScope.launch {
            val outcome = withTimeoutOrNull(TIMEOUT_MS) {
                ZeroTier.state.first { st -> ZeroTier.isReady(distroId) || problem(st) != null }
            }
            when {
                outcome == null -> fail(getString(R.string.zt_err_timeout))
                ZeroTier.isReady(distroId) -> routeAllChecks()
                else -> fail(problem(outcome) ?: getString(R.string.zt_err_timeout))
            }
        }
    }

    /**
     * A distro routing all traffic also needs: the tunnel interface known
     * (for tawcroot's policy), the self-test passing, and its exit node
     * answering (else the choice to start anyway).
     */
    private suspend fun routeAllChecks() {
        val net = ZeroTier.connectedRouteAllFor(distroId) ?: return succeed()
        val ready = withTimeoutOrNull(TUN_WAIT_MS) {
            ZeroTier.state.first { it.tunIndex > 0 && net.id in it.inTunnel }
        } ?: return fail(getString(R.string.zt_err_timeout))
        val src = ready.node.networks[net.id]?.ipv4Addresses?.firstOrNull()?.ip
            ?: return fail(getString(R.string.zt_err_timeout))
        ZeroTier.writePolicies()
        dialog?.setMessage(getString(R.string.zt_checking_message, net.label))
        ZtSelfTest.run(this, distroId, src)?.let { why ->
            return fail(getString(R.string.zt_err_selftest, net.label, why))
        }
        dialog?.setMessage(getString(R.string.zt_exit_wait_message, net.label))
        val exit = withTimeoutOrNull(EXIT_WAIT_MS) { exitAnswers(net) } ?: run {
            offerStartAnyway(net)
            // Still waiting behind the question: starts by itself if it answers.
            exitAnswers(net)
        }
        if (net.id in exit.inTunnel) succeed() else fail(getString(R.string.zt_err_dropped, net.label))
    }

    /** Waits until [net]'s exit node answers, or [net] left the tunnel. */
    private suspend fun exitAnswers(net: ZtNetwork): ZeroTier.State =
        ZeroTier.state.first { it.node.networks[net.id]?.exitOk == true || net.id !in it.inTunnel }

    private fun offerStartAnyway(net: ZtNetwork) {
        if (done) return
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_exit_title)
            .setMessage(getString(R.string.zt_exit_message, net.label))
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancel() }
            .setPositiveButton(R.string.zt_start_anyway) { _, _ -> succeed() }
            .setOnCancelListener { cancel() }
            .show()
    }

    /** Why the distro's networks can't connect, or null while they still might. */
    private fun problem(st: ZeroTier.State): String? {
        st.nodeError?.let { return getString(R.string.zt_err_node, it) }
        for (n in ZeroTier.networksFor(distroId)) {
            if (n.id !in st.wanted) return getString(R.string.zt_err_dropped, n.label)
            if (n.id in st.wifiOff) continue
            st.problems[n.id]?.let { return "${n.label}: $it" }
            when (st.node.networks[n.id]?.status) {
                "ACCESS_DENIED" -> return getString(R.string.zt_err_not_authorized, n.label, st.node.address)
                "NOT_FOUND" -> return getString(R.string.zt_err_not_found, n.label)
                "CLIENT_TOO_OLD", "PORT_ERROR", "AUTHENTICATION_REQUIRED" ->
                    return getString(R.string.zt_err_status, n.label, st.node.networks[n.id]?.status)
            }
        }
        return null
    }

    private fun succeed() {
        if (done) return
        done = true
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        val action = ZtGate.take(token)
        finish()
        action?.invoke()
    }

    private fun fail(message: String) {
        if (done) return
        done = true
        ZtGate.take(token)
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.zt_failed_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private fun cancel() {
        if (done) return
        done = true
        job?.cancel()
        ZtGate.take(token)
        finish()
    }

    override fun onDestroy() {
        // Gone without an outcome (e.g. task removed): drop the start.
        if (!done) ZtGate.take(token)
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_DISTRO = "distro"
        private const val EXTRA_TOKEN = "token"
        private const val TIMEOUT_MS = 30_000L
        private const val TUN_WAIT_MS = 5_000L
        private const val EXIT_WAIT_MS = 10_000L

        fun intent(context: Context, distroId: String, token: Int): Intent =
            Intent(context, ZtConnectActivity::class.java)
                .putExtra(EXTRA_DISTRO, distroId)
                .putExtra(EXTRA_TOKEN, token)
    }
}
