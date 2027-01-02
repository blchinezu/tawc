package me.phie.tawc.sync

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/**
 * One thing kept the same on every device: a website, the changes to a
 * tile, an app... [data] is its content as canonical JSON ([Json]), null
 * once it was deleted. The newer of two versions wins; see notes/sync.md.
 */
data class SyncItem(
    /** When it was changed, in ms; always later than the version it replaced. */
    val time: Long,
    /** The device that changed it ([SyncConfig.device]). */
    val by: String,
    val data: String?,
) {
    val version: Version get() = Version(time, by)
    val deleted: Boolean get() = data == null

    fun newerThan(other: SyncItem?): Boolean = other == null || version > other.version

    fun json(): JSONObject? = data?.let(::JSONObject)

    data class Version(val time: Long, val by: String) : Comparable<Version> {
        override fun compareTo(other: Version): Int = compareValuesBy(this, other, { it.time }, { it.by })
    }

    companion object {
        /** The time of a change made at [at] to an item that was [before]. */
        fun stamp(at: Long, before: SyncItem?): Long = maxOf(at, (before?.time ?: 0) + 1)
    }
}

/** Item keys: `<kind>:<name>`. Keys of kinds this build doesn't know are kept and passed on. */
object SyncKey {
    /** A website or tile of the user's own; the name is made up where it was added. */
    const val TILE = "tile:"
    /** What the user changed about another tile, by its entry id. */
    const val CHANGE = "change:"
    /** A distro's ZeroTier networks, all in one. */
    const val ZEROTIER = "zerotier"
    /** The distro's own choices for all its apps ([DistroSettings]), in one. */
    const val SETTINGS = "settings"
    /** The device's lock password, as a hash ([me.phie.tawc.lock.LockPassword]). */
    const val LOCK = "lock"
    /** The passwords of an SSH tile, encrypted once more, by the name part of its [TILE] key ([PasswordSync]). */
    const val PASSWORDS = "passwords:"
    /** How to tell the passphrase for those, one for the whole share. */
    const val PASSPHRASE = "passphrase"
    /** The name of a group of Apps, by its id ([GroupSync]). */
    const val GROUP = "group:"
    /** The order of those, in one. */
    const val GROUPS = "groups"
    /** A folder of another machine, by the id it got where it was added ([FolderSync]). */
    const val FOLDER = "folder:"
    /** An app of Install apps, by its catalog id. */
    const val APP = "app:"
    /** `package:<distro key>:<name>`. */
    const val PACKAGE = "package:"
    /** `repo:<distro key>:<name>`. */
    const val REPO = "repo:"

    fun pkg(distro: String, name: String) = "$PACKAGE$distro:$name"
    fun repo(distro: String, name: String) = "$REPO$distro:$name"

    /** The name part of an app's, package's or repo's key. */
    fun nameOf(key: String): String = if (key.startsWith(APP)) key.removePrefix(APP) else key.substringAfter(':').substringAfter(':')

    /** Whether [key] is something a distro of the kind [distro] has. */
    fun isInstallable(key: String, distro: String): Boolean =
        key.startsWith(APP) || key.startsWith("$PACKAGE$distro:") || key.startsWith("$REPO$distro:")
}

/** JSON text that is equal for equal content: keys sorted, no spaces. */
object Json {
    fun canonical(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    fun parse(text: String): Any? = JSONTokener(text).nextValue()

    fun same(a: Any?, b: Any?): Boolean = canonical(a) == canonical(b)

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null, JSONObject.NULL -> sb.append("null")
            is JSONObject -> {
                sb.append('{')
                v.keys().asSequence().toList().sorted().forEachIndexed { i, k ->
                    if (i > 0) sb.append(',')
                    sb.append(JSONObject.quote(k)).append(':')
                    write(sb, v.get(k))
                }
                sb.append('}')
            }
            is JSONArray -> {
                sb.append('[')
                for (i in 0 until v.length()) {
                    if (i > 0) sb.append(',')
                    write(sb, v.get(i))
                }
                sb.append(']')
            }
            is Boolean -> sb.append(v)
            // 1 and 1.0 are the same number, whatever parsed them.
            is Number -> {
                val d = v.toDouble()
                if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(d)
            }
            else -> sb.append(JSONObject.quote(v.toString()))
        }
    }

    fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).take(16).joinToString("") { "%02x".format(it) }

    fun hash(text: String): String = hash(text.toByteArray())
}

/**
 * What one device writes into the sync folder, encrypted ([SyncFolder]): every item
 * as that device knows it. Only that device writes it, so Syncthing never
 * has two versions to choose from.
 */
data class DeviceFile(
    val device: String,
    /** What the user calls the device. */
    val name: String,
    /** Its distro's `Distro.key`. */
    val distro: String,
    val items: Map<String, SyncItem>,
) {
    fun toJson(): String = JSONObject().apply {
        put("format", FORMAT)
        put("device", device)
        put("name", name)
        put("distro", distro)
        put("items", itemsToJson(items))
    }.let { Json.canonical(it) } + "\n"

    /** Written by a newer TAWC in a way this one can't read. */
    class TooNew : Exception()

    companion object {
        const val FORMAT = 1

        /** Null when [text] is no such file (half written, something else). Throws [TooNew]. */
        fun parse(text: String): DeviceFile? {
            val o = runCatching { Json.parse(text) as? JSONObject }.getOrNull() ?: return null
            if (o.optInt("format", 0) > FORMAT) throw TooNew()
            if (o.optInt("format", 0) < 1) return null
            val device = (o.opt("device") as? String)?.ifEmpty { null } ?: return null
            return DeviceFile(
                device = device,
                name = o.optString("name"),
                distro = o.optString("distro"),
                items = itemsFromJson(o.optJSONObject("items") ?: return null),
            )
        }

        fun itemsToJson(items: Map<String, SyncItem>): JSONObject = JSONObject().apply {
            for ((key, item) in items) put(key, JSONObject().apply {
                put("t", item.time)
                put("by", item.by)
                item.data?.let { put("d", Json.parse(it)) }
            })
        }

        fun itemsFromJson(o: JSONObject): Map<String, SyncItem> = buildMap {
            for (key in o.keys()) {
                val i = o.optJSONObject(key) ?: continue
                val time = (i.opt("t") as? Number)?.toLong() ?: continue
                val by = i.opt("by") as? String ?: continue
                put(key, SyncItem(time, by, i.optJSONObject("d")?.let(Json::canonical)))
            }
        }

        /** The newest version of every item in [files]. */
        fun merge(files: Collection<DeviceFile>): Map<String, SyncItem> {
            val out = HashMap<String, SyncItem>()
            for (f in files) for ((key, item) in f.items) if (item.newerThan(out[key])) out[key] = item
            return out
        }
    }
}
