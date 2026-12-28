package me.phie.tawc.zerotier

import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** One ZeroTier network configured in TAWC's ZeroTier screen (notes/zerotier.md). */
data class ZtNetwork(
    /** 16 lowercase hex digits. */
    val id: String,
    /** Last name seen from the network's controller; empty until joined. */
    val name: String = "",
    val routeAll: Boolean = false,
    val share: Boolean = false,
    /** Disconnect once the last process of its linked distros ends. */
    val autoDisconnect: Boolean = true,
    /** With [routeAll]: ando is blocked in linked distros. */
    val blockAndo: Boolean = true,
    /** Linked distro (install) ids. */
    val distros: Set<String> = emptySet(),
    /** Wi-Fi names, as typed, on which this network stays off. */
    val offOnWifi: List<String> = emptyList(),
    /**
     * Came from another device (notes/sync.md), and this one wasn't let in
     * yet: starts don't wait for it, unless it routes everything.
     */
    val waiting: Boolean = false,
) {
    val label: String get() = name.ifEmpty { id }

    /** The listed Wi-Fi name matching one of [wifiNames], if any. */
    fun wifiMatch(wifiNames: Collection<String>): String? {
        if (offOnWifi.isEmpty() || wifiNames.isEmpty()) return null
        val keys = wifiNames.map { wifiKey(it) }.toSet()
        return offOnWifi.firstOrNull { wifiKey(it) in keys }
    }

    /** With [wifiName] listed (once, whatever its case). */
    fun withWifi(wifiName: String): ZtNetwork =
        if (offOnWifi.any { wifiKey(it) == wifiKey(wifiName) }) this else copy(offOnWifi = offOnWifi + wifiName)

    fun toJson(): JSONObject = synced()
        .put("distros", JSONArray(distros.sorted()))
        .apply { if (waiting) put("waiting", true) }

    /** What is the same on every device. */
    fun synced(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("routeAll", routeAll)
        .put("share", share)
        .put("autoDisconnect", autoDisconnect)
        .put("blockAndo", blockAndo)
        .put("offOnWifi", JSONArray(offOnWifi))

    companion object {
        private val ID = Regex("[0-9a-f]{16}")

        /**
         * Two networks that can't be in the tunnel together: a shared one
         * and a route-all one that isn't shared (its "everything" route
         * would cover every app), or two shared route-all ones (the phone
         * has one way out).
         */
        fun incompatible(aShared: Boolean, aAll: Boolean, bShared: Boolean, bAll: Boolean): Boolean =
            (aShared && bAll && !bShared) || (bShared && aAll && !aShared) || (aShared && aAll && bShared && bAll)

        /** What Wi-Fi names are compared by: case and outer spaces ignored. */
        fun wifiKey(name: String): String = name.trim().lowercase()

        /** A Wi-Fi name as typed, or null when empty or longer than one can be (32 bytes). */
        fun cleanWifiName(raw: String): String? =
            raw.trim().takeIf { it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= 32 }

        /** Networks whose Wi-Fi list names one of [wifiNames]: id to the listed name. */
        fun wifiMatches(networks: List<ZtNetwork>, wifiNames: Collection<String>): Map<String, String> =
            if (wifiNames.isEmpty()) emptyMap() else networks.mapNotNull { n -> n.wifiMatch(wifiNames)?.let { n.id to it } }.toMap()

        /** A network id as typed: 16 hex digits, any case, spaces ignored. */
        fun normalizeId(raw: String): String? =
            raw.filterNot { it.isWhitespace() }.lowercase().takeIf { ID.matches(it) }

        fun fromJson(o: JSONObject): ZtNetwork? {
            val id = normalizeId(o.optString("id")) ?: return null
            val distros = o.optJSONArray("distros")
            val wifi = o.optJSONArray("offOnWifi")
            return ZtNetwork(
                id = id,
                name = o.optString("name"),
                routeAll = o.optBoolean("routeAll", false),
                share = o.optBoolean("share", false),
                autoDisconnect = o.optBoolean("autoDisconnect", true),
                blockAndo = o.optBoolean("blockAndo", true),
                distros = buildSet {
                    if (distros != null) for (i in 0 until distros.length()) distros.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
                },
                offOnWifi = if (wifi == null) emptyList() else {
                    (0 until wifi.length()).mapNotNull { cleanWifiName(wifi.optString(it)) }.distinctBy { wifiKey(it) }
                },
                waiting = o.optBoolean("waiting", false),
            )
        }

        /** The stored list; unreadable or unknown content gives no networks. */
        fun parseList(text: String): List<ZtNetwork> {
            val root = runCatching { JSONTokener(text).nextValue() as? JSONObject }.getOrNull() ?: return emptyList()
            val arr = root.optJSONArray("networks") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::fromJson) }.distinctBy { it.id }
        }

        fun listToJson(networks: List<ZtNetwork>): String =
            JSONObject().put("networks", JSONArray(networks.map { it.toJson() })).toString(2)
    }
}

/** `<filesDir>/zerotier/networks.json`. Not thread-safe: main thread only. */
class ZtStore(private val file: File) {
    /** The list is what the user made it: read or written here. An empty one from a missing or broken file isn't. */
    @Volatile
    var known = false
        private set

    fun load(): List<ZtNetwork> = runCatching { ZtNetwork.parseList(file.readText()) }
        .onSuccess { known = true }.getOrDefault(emptyList())

    fun save(networks: List<ZtNetwork>) {
        file.parentFile?.mkdirs()
        atomicWriteText(file, ZtNetwork.listToJson(networks))
        known = true
    }
}
