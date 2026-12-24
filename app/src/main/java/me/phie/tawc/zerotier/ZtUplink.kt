package me.phie.tawc.zerotier

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress

/**
 * The network the phone's own traffic takes, never a VPN: Wi-Fi, mobile
 * data. [onChange] says when [network] is another one or none; `moved`
 * when the phone is somewhere new, by network or IPv4 address, since
 * [watch]ing began. Main thread.
 */
internal class ZtUplink(context: Context, private val onChange: (moved: Boolean) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Where the phone was last: the network and its IPv4 addresses. */
    private var place: Pair<Network, Set<InetAddress>>? = null

    /** The phone was already somewhere when watching began, and is still there. */
    private var first = false

    /** The network now, null when there is none (or not watching). */
    var network: Network? = null
        private set

    private inner class Watch : ConnectivityManager.NetworkCallback() {
        private val caps = LinkedHashMap<Network, NetworkCapabilities>()
        private val links = HashMap<Network, LinkProperties>()

        override fun onAvailable(network: Network) {
            // The best network only: this one replaces the last.
            if (BEST_ONLY) {
                caps.keys.retainAll { it == network }
                links.keys.retainAll { it == network }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            caps[network] = networkCapabilities
            look()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            links[network] = linkProperties
            look()
        }

        override fun onLost(network: Network) {
            caps.remove(network)
            links.remove(network)
            look()
        }

        private fun look() {
            if (callback !== this) return
            // Android tells the addresses last.
            val best = caps.filterKeys { it in links }.maxByOrNull { rank(it.value) }?.key
            val other = best != network
            network = best
            val now = best?.let {
                it to links.getValue(it).linkAddresses.map { a -> a.address }.filterIsInstance<Inet4Address>().toSet()
            }
            val moved = now != null && now != place && !first
            if (now != null) {
                place = now
                first = false
            }
            if (other || moved) onChange(moved)
        }
    }

    /** As Android ranks them: working ones first, then by kind. */
    private fun rank(caps: NetworkCapabilities): Int =
        (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0) + when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
            else -> 1
        }

    fun watch(on: Boolean) {
        if (on == (callback != null)) return
        if (!on) {
            runCatching { cm.unregisterNetworkCallback(callback!!) }
            callback = null
            network = null
            place = null
            return
        }
        val cb = Watch()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        callback = cb
        first = cm.activeNetwork != null
        runCatching {
            if (BEST_ONLY) cm.registerBestMatchingNetworkCallback(request, cb, main)
            else cm.registerNetworkCallback(request, cb, main)
        }.onFailure {
            Log.w("tawc", "zerotier: can't watch the phone's network", it)
            callback = null
        }
    }

    private companion object {
        /** Android 12 and newer report only the best network for a request. */
        val BEST_ONLY = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    }
}
