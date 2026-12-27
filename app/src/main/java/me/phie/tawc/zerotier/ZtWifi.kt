package me.phie.tawc.zerotier

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

/** Why the name of a Wi-Fi the phone is on isn't known. */
enum class ZtWifiUnknown { NO_PERMISSION, LOCATION_OFF, NOT_CHECKED }

/** The Wi-Fi the phone is on, as far as TAWC can tell. */
data class ZtWifiNow(
    /** Names of the Wi-Fi networks the phone is on, where known. */
    val names: Set<String> = emptySet(),
    /** Set when the phone is on a Wi-Fi whose name isn't known. */
    val unknown: ZtWifiUnknown? = null,
)

/**
 * Watches the phone's Wi-Fi connections for ZeroTier's Wi-Fi lists
 * (notes/zerotier.md). Android shows a Wi-Fi's name only with precise
 * location allowed, Location on and TAWC on screen; TAWC has no
 * background location, by choice. A name seen once stays known for that
 * connection, so going to the background changes nothing; a connection
 * made meanwhile stays unnamed until a TAWC screen resumes ([check]).
 * Main thread only.
 */
internal class ZtWifi(private val app: Context, private val onChange: (now: ZtWifiNow, moved: Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cm = app.getSystemService(ConnectivityManager::class.java)
    /** Connected Wi-Fi networks and their names (null: not known). */
    private val nets = LinkedHashMap<Network, String?>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var now = ZtWifiNow()

    /** True while a TAWC screen is resumed. */
    var onScreen = false

    private inner class Watch : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network in nets) return
            nets[network] = null
            fillNames()
            emit(moved = true)
        }

        override fun onLost(network: Network) {
            if (network !in nets) return
            nets.remove(network)
            fillNames()
            emit(moved = true)
        }
    }

    /** Watches while some network has a Wi-Fi list. */
    fun watch(on: Boolean) {
        if (on == (callback != null)) return
        if (on) {
            val cb = Watch()
            runCatching {
                cm.registerNetworkCallback(wifiRequest(), cb, main)
                callback = cb
            }.onFailure { Log.w(TAG, "zerotier: can't watch Wi-Fi", it) }
        } else {
            runCatching { cm.unregisterNetworkCallback(callback!!) }
            callback = null
            nets.clear()
            emit(moved = true)
        }
    }

    /** Fills in unknown names; called when a TAWC screen resumes. */
    fun check() {
        if (callback == null) return
        fillNames()
        emit(moved = false)
    }

    /** Android shows names only while a TAWC screen is up. */
    private fun fillNames() {
        if (nets.values.none { it == null } || !canSeeNames()) return
        if (nets.size == 1) {
            @Suppress("DEPRECATION")
            val name = runCatching { app.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid }.getOrNull()
            parseSsid(name)?.let { nets[nets.keys.single()] = it }
        }
        // Android 12+ also hands them to a callback that asks for them.
        if (onScreen && nets.values.any { it == null } && Build.VERSION.SDK_INT >= 31) askOnce()
    }

    @RequiresApi(31)
    private fun askOnce() {
        val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val name = parseSsid((caps.transportInfo as? WifiInfo)?.ssid) ?: return
                if (network in nets && nets[network] == null) {
                    nets[network] = name
                    emit(moved = false)
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(wifiRequest(), cb, main)
            main.postDelayed({ runCatching { cm.unregisterNetworkCallback(cb) } }, ASK_MS)
        }
    }

    private fun wifiRequest(): NetworkRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()

    /** Whether the phone is on a Wi-Fi, asked of Android now. */
    fun onWifi(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        cm.allNetworks.any { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }.getOrDefault(false)

    private fun canSeeNames() = blocker(app) == null

    private fun emit(moved: Boolean) {
        val unknown = if (nets.values.none { it == null }) null else blocker(app) ?: ZtWifiUnknown.NOT_CHECKED
        val n = ZtWifiNow(nets.values.filterNotNull().toSet(), unknown)
        if (n == now && !moved) return
        now = n
        onChange(n, moved)
    }

    companion object {
        private const val TAG = "tawc"
        private const val ASK_MS = 2_000L

        /** What keeps TAWC from seeing Wi-Fi names at all, if anything. */
        fun blocker(context: Context): ZtWifiUnknown? = when {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                ZtWifiUnknown.NO_PERMISSION
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled != true -> ZtWifiUnknown.LOCATION_OFF
            else -> null
        }

        /** [WifiInfo.getSSID] as a name: quotes off; null when Android hides it. */
        fun parseSsid(raw: String?): String? {
            if (raw == null || raw == "<unknown ssid>") return null
            val s = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
            return s.takeIf { it.isNotEmpty() }
        }
    }
}
