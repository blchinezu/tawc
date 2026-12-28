package me.phie.tawc.debloat

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Android's own Wireless debugging: its switch, its pages and where it listens. */
object WirelessDebugging {
    private const val TAG = "tawc"
    private const val SWITCH = "adb_wifi_enabled"

    /** How long an unused pairing lasts, in ms; 0: for good. Absent: 7 days. */
    private const val PAIRING_LIFE = "adb_allowed_connection_time"

    const val PAIRING = "_adb-tls-pairing._tcp"
    const val CONNECT = "_adb-tls-connect._tcp"

    /** TAWC may switch it, granted over the first connection ([ShellHelper]). */
    fun canSwitch(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Also right on Android 17, which hides only the switch for USB. */
    fun isOn(context: Context): Boolean =
        runCatching { Settings.Global.getInt(context.contentResolver, SWITCH, 0) }.getOrDefault(0) != 0

    fun switch(context: Context, on: Boolean) {
        Settings.Global.putInt(context.contentResolver, SWITCH, if (on) 1 else 0)
    }

    /** Keep a pairing that isn't used for a week. True if this changed it. */
    fun keepPairings(context: Context): Boolean {
        if (Settings.Global.getString(context.contentResolver, PAIRING_LIFE) != null) return false
        return Settings.Global.putString(context.contentResolver, PAIRING_LIFE, "0")
    }

    fun letPairingsEnd(context: Context) {
        Settings.Global.putString(context.contentResolver, PAIRING_LIFE, null)
    }

    /** Null: can't tell. Android 17 reports them as off to every app. */
    fun developerOptions(context: Context): Boolean? = when {
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0 -> true
        isOn(context) -> true
        Build.VERSION.SDK_INT >= 37 -> null
        else -> false
    }

    /** Without Wi-Fi Android switches it off again at once. */
    fun hasWifi(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        }
    }

    /** The page itself first (what a long press on its Quick Settings tile opens), then the list it is in. */
    fun open(context: Context): Boolean {
        val page = Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES")
            .setPackage("com.android.settings")
            .putExtra(
                Intent.EXTRA_COMPONENT_NAME,
                ComponentName("com.android.settings", "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"),
            )
        val list = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        return listOf(page, list).any { start(context, it) }
    }

    /** Where the build number is that switches Developer options on. */
    fun openAbout(context: Context): Boolean = start(context, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        true
    } catch (e: Exception) {
        Log.w(TAG, "debloater: ${intent.action}: ${e.message}")
        false
    }

    /** Where this device's own debugging of [type] listens, `address:port`, or null after [timeoutMs]. Blocking. */
    fun find(context: Context, type: String, timeoutMs: Long, tick: () -> Unit = {}): String? {
        val found = LinkedBlockingQueue<String>()
        Search(context, type) { it?.let(found::add) }.use {
            val end = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return null
                found.poll(minOf(left, 500), TimeUnit.MILLISECONDS)?.let { return it }
                tick()
            }
        }
    }

    /**
     * Android announces its debugging ports on the local network; this
     * listens until closed. [onFound] gets the address of this device's
     * own service, never another's, and null when it is gone.
     */
    class Search(context: Context, private val type: String, private val onFound: (String?) -> Unit) : Closeable {
        private val nsd = context.getSystemService(NsdManager::class.java)
        private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "tawc-debloater-find").apply { isDaemon = true } }
        private var name: String? = null

        @Volatile
        private var closed = false

        private val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = later { resolve(info) }
            override fun onServiceLost(info: NsdServiceInfo) = later {
                if (info.serviceName == name) {
                    name = null
                    onFound(null)
                }
            }
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) {
                Log.w(TAG, "debloater: search for $type failed ($error)")
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }

        init {
            nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        }

        private fun later(delayMs: Long = 0, work: () -> Unit) {
            if (closed) return
            runCatching {
                worker.schedule({
                    // close() interrupts what is under way.
                    runCatching { if (!closed) work() }
                        .onFailure { if (!closed) Log.w(TAG, "debloater: search failed", it) }
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        }

        /**
         * One at a time, as older versions take only one. A port that
         * doesn't answer yet is tried again after the others: Android
         * lists ports of before for minutes, under names like the new one's.
         */
        private fun resolve(info: NsdServiceInfo, tries: Int = 5) {
            val r = resolveOnce(info)
            @Suppress("DEPRECATION")
            val host = r?.host
            if (r != null && host != null) {
                if (!isOwn(host)) return
                address(host, r.port)?.let {
                    name = info.serviceName
                    return onFound(it)
                }
            }
            if (tries > 1) later(400) { resolve(info, tries - 1) }
        }

        private fun resolveOnce(info: NsdServiceInfo): NsdServiceInfo? {
            val answer = LinkedBlockingQueue<List<NsdServiceInfo>>()
            @Suppress("DEPRECATION")
            nsd?.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(resolved: NsdServiceInfo) { answer.add(listOf(resolved)) }
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) { answer.add(emptyList()) }
            })
            return answer.poll(2, TimeUnit.SECONDS)?.firstOrNull()
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { nsd?.stopServiceDiscovery(listener) }
            worker.shutdownNow()
        }
    }

    private fun isOwn(host: InetAddress): Boolean = host.isLoopbackAddress ||
        runCatching { NetworkInterface.getByInetAddress(host) != null }.getOrDefault(false)

    /** Loopback where it answers there; Android 17 may listen on the Wi-Fi's address only. */
    private fun address(host: InetAddress, port: Int): String? {
        val own = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { runCatching { it.isUp }.getOrDefault(false) }
            .flatMap { it.inetAddresses.asSequence() }
            .filter { it is java.net.Inet4Address && !it.isLoopbackAddress }
        val tries = sequenceOf(InetAddress.getByName("127.0.0.1")) +
            (if (host is java.net.Inet4Address) sequenceOf(host) else own)
        return tries.firstOrNull { answers(it, port) }?.let { "${it.hostAddress}:$port" }
    }

    private fun answers(address: InetAddress, port: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress(address, port), 1000) } }.isSuccess
}
