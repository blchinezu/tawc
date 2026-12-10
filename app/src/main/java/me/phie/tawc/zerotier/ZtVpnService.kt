package me.phie.tawc.zerotier

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge

/**
 * TAWC's tunnel: one Android VPN covering only TAWC (or every app while
 * a network shared with all apps is connected), carrying the connected
 * ZeroTier networks ([ZtTunnelSpec]). The fd goes straight to
 * the native node, which bridges it to the networks; the node owns and
 * closes it. A new spec re-establishes (Android swaps the interface in
 * place while the app list stays the same). Driven by [ZeroTier] on the
 * main thread.
 */
class ZtVpnService : VpnService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val spec = pending
        pending = null
        if (spec != null) establishTunnel(spec) else if (current == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun establishTunnel(spec: ZtTunnelSpec) {
        val builder = Builder()
            .setSession(getString(R.string.zt_vpn_session))
            .setMtu(spec.mtu)
            .setBlocking(false)
        val pfd = try {
            for (a in spec.addresses) builder.addAddress(a.ip, a.bits)
            for (r in spec.routes) builder.addRoute(r.ip, r.bits)
            // Only TAWC, unless a network is shared with every app.
            if (!spec.allApps) builder.addAllowedApplication(packageName)
            for (d in spec.dnsServers) runCatching { builder.addDnsServer(d) }
            for (d in spec.searchDomains) runCatching { builder.addSearchDomain(d) }
            // ZeroTier's own UDP must never enter the tunnel it carries.
            for (fd in NativeBridge.nativeZtSockets()) protect(fd)
            builder.establish()
        } catch (e: Exception) {
            Log.w(TAG, "zerotier: establish failed", e)
            null
        }
        if (pfd == null) {
            current = null
            ZeroTier.onTunnelFailed(getString(R.string.zt_why_no_permission))
            stopSelf()
            return
        }
        current = spec
        val index = NativeBridge.nativeZtSetTunnel(pfd.detachFd(), spec.networkIds.joinToString(","), spec.routeAllIds.joinToString(","))
        ZeroTier.onTunnelUp(spec, index)
    }

    private fun shutdown() {
        current = null
        NativeBridge.nativeZtClearTunnel()
        stopSelf()
    }

    override fun onRevoke() {
        current = null
        ZeroTier.onRevoked()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "tawc"
        private var instance: ZtVpnService? = null
        private var pending: ZtTunnelSpec? = null
        private var current: ZtTunnelSpec? = null

        /** Establish (or re-establish) the tunnel for [spec]. Main thread. */
        fun apply(context: Context, spec: ZtTunnelSpec) {
            val s = instance
            if (s != null) {
                s.establishTunnel(spec)
            } else {
                pending = spec
                context.startService(Intent(context, ZtVpnService::class.java))
            }
        }

        /** Close the tunnel. Main thread. */
        fun stop(context: Context) {
            pending = null
            instance?.shutdown()
        }
    }
}
