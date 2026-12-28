package me.phie.tawc.sync

import org.json.JSONObject
import java.security.SecureRandom

/** A folder as the guest of [distro] sees it (it may be in one of its binds). */
data class GuestFolder(val distro: String, val path: String) {
    fun toJson(): JSONObject = JSONObject().put("distro", distro).put("path", path)

    companion object {
        fun fromJson(o: JSONObject?): GuestFolder? {
            val distro = (o?.opt("distro") as? String)?.ifEmpty { null } ?: return null
            val path = (o.opt("path") as? String)?.takeIf { it.startsWith("/") } ?: return null
            return GuestFolder(distro, path)
        }
    }
}

/**
 * A distro's sync settings, `<distros>/<id>/sync/config.json`. Outside the
 * installation record on purpose: an export doesn't carry it, so an
 * imported distro starts with sync off.
 */
data class SyncConfig(
    /** This distro in the sync folder; made up once, never reused. */
    val device: String,
    val on: Boolean = false,
    val folder: GuestFolder? = null,
    /** The subfolder of [folder] that holds what is shared, by default the distro's name. */
    val share: String = "",
    /** Apps from other devices install and uninstall only after a question. */
    val askInstalls: Boolean = false,
) {
    /** What [SyncState] belongs to: with another folder or name sync starts over. */
    val place: String get() = "${folder?.distro}:${folder?.path}/$share"

    fun toJson(): String = JSONObject().apply {
        put("device", device)
        put("on", on)
        folder?.let { put("folder", it.toJson()) }
        put("share", share)
        put("askInstalls", askInstalls)
    }.toString(2)

    companion object {
        fun new(share: String): SyncConfig = SyncConfig(newId(10), share = cleanShare(share).orEmpty())

        fun fromJson(text: String): SyncConfig? {
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
            return SyncConfig(
                device = o.optString("device").takeIf { DEVICE.matches(it) } ?: return null,
                on = o.optBoolean("on", false),
                folder = GuestFolder.fromJson(o.optJSONObject("folder")),
                share = cleanShare(o.optString("share")).orEmpty(),
                askInstalls = o.optBoolean("askInstalls", false),
            )
        }

        private val DEVICE = Regex("[a-z0-9]{6,32}")
        private const val ID_CHARS = "abcdefghijkmnpqrstuvwxyz23456789"

        fun newId(length: Int): String {
            val r = SecureRandom()
            return (1..length).map { ID_CHARS[r.nextInt(ID_CHARS.length)] }.joinToString("")
        }

        /**
         * [raw] as a folder name every device can have (Android's shared
         * storage refuses some characters), or null when nothing is left.
         */
        fun cleanShare(raw: String): String? = raw
            .map { if (it.code < 32 || it in "\\/:*?\"<>|") ' ' else it }.joinToString("")
            .trim().trimStart('.').trimEnd('.', ' ').take(60).trim().ifEmpty { null }
    }
}

/** What this device last did about one item. */
data class Applied(
    /** The version dealt with; null: none yet. */
    val version: SyncItem.Version? = null,
    /** Of what the item is here ([Json.hash]); null: not here. */
    val hash: String? = null,
    /** A tile's entry id here. */
    val localId: String? = null,
    /** An icon that hasn't arrived yet, and the one the tile has instead. */
    val waitsForIcon: String? = null,
    val iconMeanwhile: String? = null,
    /** An install or uninstall that didn't happen ([Outcome]). */
    val outcome: Outcome? = null,
    val tries: Int = 0,
) {
    val here: Boolean get() = hash != null

    enum class Outcome {
        /** Not in this distro's repositories. */
        UNAVAILABLE,
        FAILED,
        /** The user doesn't want it on this device. */
        SKIPPED,
        /** Only goes with other packages: [SyncState.along]. */
        TAKES_OTHERS,
    }

    fun toJson(): JSONObject = JSONObject().apply {
        version?.let { put("t", it.time).put("by", it.by) }
        hash?.let { put("hash", it) }
        localId?.let { put("id", it) }
        waitsForIcon?.let { put("icon", it) }
        iconMeanwhile?.let { put("iconNow", it) }
        outcome?.let { put("outcome", it.name) }
        if (tries > 0) put("tries", tries)
    }

    companion object {
        fun fromJson(o: JSONObject): Applied {
            fun str(k: String) = o.opt(k) as? String
            return Applied(
                version = str("by")?.let { by -> (o.opt("t") as? Number)?.let { SyncItem.Version(it.toLong(), by) } },
                hash = str("hash"),
                localId = str("id"),
                waitsForIcon = str("icon"),
                iconMeanwhile = str("iconNow"),
                outcome = str("outcome")?.let { n -> Outcome.entries.firstOrNull { it.name == n } },
                tries = o.optInt("tries", 0),
            )
        }
    }
}

/**
 * What a distro remembers between passes, `<distros>/<id>/sync/state.json`:
 * the items as it last knew them and what it did about each. Tells a change
 * made here from one that came from elsewhere.
 */
data class SyncState(
    /** Folder and share it belongs to ([SyncConfig.place]): another place starts over. */
    val place: String,
    val items: Map<String, SyncItem> = emptyMap(),
    val applied: Map<String, Applied> = emptyMap(),
    /** Where the package manager's log was last read to ([PackageLog.Position]), by file. */
    val logs: Map<String, String> = emptyMap(),
    /** Packages that would go along with one that is to be removed, by its key. */
    val along: Map<String, List<String>> = emptyMap(),
    /** The user said "Later" or stopped an install: ask before the next one. */
    val ask: Boolean = false,
) {
    fun toJson(): String = JSONObject().apply {
        put("place", place)
        put("items", DeviceFile.itemsToJson(items))
        put("applied", JSONObject().apply { for ((k, v) in applied) put(k, v.toJson()) })
        put("logs", JSONObject(logs))
        if (along.isNotEmpty()) put("along", JSONObject(along.mapValues { org.json.JSONArray(it.value) }))
        if (ask) put("ask", true)
    }.toString()

    companion object {
        fun fromJson(text: String): SyncState? {
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
            return SyncState(
                place = o.opt("place") as? String ?: return null,
                items = DeviceFile.itemsFromJson(o.optJSONObject("items") ?: return null),
                applied = o.optJSONObject("applied")?.let { a ->
                    buildMap { for (k in a.keys()) a.optJSONObject(k)?.let { put(k, Applied.fromJson(it)) } }
                } ?: return null,
                logs = o.optJSONObject("logs")?.let { l -> buildMap { for (k in l.keys()) put(k, l.optString(k)) } }.orEmpty(),
                along = o.optJSONObject("along")?.let { l ->
                    buildMap {
                        for (k in l.keys()) l.optJSONArray(k)?.let { a -> put(k, (0 until a.length()).map { a.optString(it) }) }
                    }
                }.orEmpty(),
                ask = o.optBoolean("ask", false),
            )
        }
    }
}
