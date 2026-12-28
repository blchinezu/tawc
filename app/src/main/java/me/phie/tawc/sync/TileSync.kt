package me.phie.tawc.sync

import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.install.Installation
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.LauncherEntry
import org.json.JSONObject

/**
 * Websites, the user's own tiles and changes to other tiles: a distro's
 * [LauncherEntries] against the items of the sync folder. Pure; runs under
 * the launcher store's lock.
 *
 * An item's data: `fields` ([EntryFields] without what stays on the device),
 * `icon` ([Json.hash] of the PNG in `icons/`) and, for the user's own tiles,
 * `id`: the entry id it would like, which another tile may have here.
 */
class TileSync(
    private val device: String,
    private val now: Long,
    /** When the store was last written: that is when what differs in it was changed, at the latest. */
    private val editedAt: Long,
    /** The first time with this folder: both sides are put together and nothing goes. */
    private val joining: Boolean,
    /** [Json.hash] of a file in the store's `icons/`, or null. */
    private val iconHash: (file: String) -> String?,
    /** Puts the synced icon with this hash into the store's `icons/`; its file name, or null when it hasn't arrived. */
    private val takeIcon: (hash: String, slug: String) -> String?,
) {
    class Result(
        val store: LauncherEntries,
        val items: Map<String, SyncItem>,
        val applied: Map<String, Applied>,
        /** Names, for the question before the first sync. */
        val added: List<String>,
        val changed: List<String>,
        val sent: List<String>,
        /** Entry ids and names of tiles that went. */
        val removed: Map<String, String>,
        /** Entry ids of the tiles that were added or changed. */
        val touched: Set<String>,
    )

    private class Local(val key: String, val id: String, val fields: EntryFields, val icon: String?) {
        val hash: String = Json.hash(Json.canonical(body(fields, icon)))
        val name: String get() = fields.name ?: id
    }

    fun merge(
        before: LauncherEntries,
        items: Map<String, SyncItem>,
        applied: Map<String, Applied>,
        remote: Map<String, SyncItem>,
    ): Result {
        var store = before
        val mine = LinkedHashMap(items.filterKeys(::handles))
        val done = HashMap(applied.filterKeys(::handles))
        val theirs = remote.filterKeys(::handles)
        val added = ArrayList<String>()
        val changed = ArrayList<String>()
        val sent = ArrayList<String>()
        val removed = LinkedHashMap<String, String>()
        val touched = LinkedHashSet<String>()

        fun local(key: String, id: String, fields: EntryFields) =
            Local(key, id, fields, fields.iconFile?.let(iconHash))

        // What is here, by key. A tile of the user's own that is new gets one.
        val free = if (joining) theirs.filter { it.key.startsWith(SyncKey.TILE) && !it.value.deleted }.toMutableMap() else HashMap()
        val keyOf = done.entries.mapNotNull { (k, a) -> a.localId?.let { it to k } }.toMap()
        val locals = LinkedHashMap<String, Local>()
        for ((id, fields) in store.shortcuts) {
            val key = keyOf[id]
                ?: free.entries.filter { sameTile(fields, it.value) }
                    .minByOrNull { (if (nameIn(it.value) == fields.name) "0" else "1") + it.key }?.key?.also { free.remove(it) }
                ?: (SyncKey.TILE + SyncConfig.newId(8))
            locals[key] = local(key, id, fields)
        }
        for ((id, fields) in store.overrides) {
            val l = local(SyncKey.CHANGE + id, id, fields)
            if (!isEmpty(fields, l.icon)) locals[l.key] = l
        }

        // Changes made here.
        for ((key, l) in locals) {
            val a = done[key]
            if (a != null && a.hash == l.hash) continue
            val old = mine[key]
            val theirItem = theirs[key]?.takeIf { joining && !it.deleted }
            val data = body(l.fields, if (a?.waitsForIcon != null && l.icon == a.iconMeanwhile) a.waitsForIcon else l.icon)
            if (key.startsWith(SyncKey.TILE)) {
                data.put("id", (old ?: theirItem)?.json()?.optString("id")?.ifEmpty { null } ?: l.id)
            }
            if (theirItem != null) {
                // Here and there from before: what both have set is theirs.
                val both = union(theirItem.json() ?: JSONObject(), data)
                val text = Json.canonical(both)
                mine[key] = if (text == theirItem.data) theirItem else SyncItem(SyncItem.stamp(now, theirItem), device, text)
                if (text != theirItem.data) sent += l.name
                done[key] = Applied(version = null, hash = l.hash, localId = l.id)
                continue
            }
            // Nothing that is here goes with the first sync, whatever was deleted elsewhere.
            val before0 = if (joining) theirs[key] ?: old else old
            val item = SyncItem(SyncItem.stamp(if (joining) now else editedAt, before0), device, Json.canonical(data))
            mine[key] = item
            done[key] = (a ?: Applied()).copy(version = item.version, hash = l.hash, localId = l.id)
            sent += l.name
        }
        for ((key, a) in done.toMap()) {
            if (!a.here || key in locals) continue
            val item = SyncItem(SyncItem.stamp(editedAt, mine[key]), device, null)
            mine[key] = item
            done[key] = Applied(version = item.version)
        }

        // Changes from elsewhere.
        for ((key, item) in theirs) if (item.newerThan(mine[key])) mine[key] = item
        for ((key, item) in mine) {
            val a = done[key]
            val own = key.startsWith(SyncKey.TILE)
            val id = if (own) a?.localId?.takeIf { it in store.shortcuts } else key.removePrefix(SyncKey.CHANGE)
            val have = if (own) id?.let { store.shortcuts[it] } else store.overrides[id]
            if (a != null && a.version == item.version) {
                val hash = a.waitsForIcon ?: continue
                if (id == null || have == null || local(key, id, have).hash != a.hash) continue
                val file = takeIcon(hash, slug(have, id)) ?: continue
                val fields = have.copy(iconFile = file)
                store = if (own) store.withShortcut(id, fields) else store.withOverride(id, fields)
                done[key] = a.copy(hash = local(key, id, fields).hash, waitsForIcon = null, iconMeanwhile = null)
                touched += id
                continue
            }
            val body = item.json()
            if (body == null) {
                if (id != null && have != null) {
                    if (own) {
                        store = store.withoutShortcut(id)
                        removed[id] = have.name ?: id
                    } else {
                        store = store.withOverride(id, deviceOnly(have))
                        touched += id
                    }
                }
                done[key] = Applied(version = item.version)
                continue
            }
            var fields = EntryFields.fromJson(body.optJSONObject("fields") ?: JSONObject())
            // Of most entries TAWC brings itself only the hiding can be changed.
            if (!own && id != null && LauncherEntry.Builtin.fromId(id)?.editable == false) fields = EntryFields(hidden = fields.hidden)
            val target = id ?: idFor(store, body, fields)
            val haveIcon = have?.iconFile?.let(iconHash)
            val wanted = (body.opt("icon") as? String)?.ifEmpty { null }
            val file = when (wanted) {
                null -> null
                haveIcon -> have?.iconFile
                else -> takeIcon(wanted, slug(fields, target))
            }
            val waits = wanted != null && file == null
            fields = fields.copy(
                iconFile = if (waits) have?.iconFile else file,
                display = withDeviceOnly(fields.display, have?.display),
            )
            store = if (own) store.withShortcut(target, fields) else store.withOverride(target, fields)
            val l = local(key, target, fields)
            if (have == null && own) added += l.name else if (a?.hash != l.hash) changed += l.name
            touched += target
            done[key] = Applied(
                version = item.version,
                hash = l.hash.takeUnless { !own && isEmpty(fields, l.icon) },
                localId = target.takeIf { own },
                waitsForIcon = wanted.takeIf { waits },
                iconMeanwhile = haveIcon.takeIf { waits },
            )
        }
        return Result(store, mine, done, added, changed, sent, removed, touched)
    }

    private fun idFor(store: LauncherEntries, body: JSONObject, fields: EntryFields): String {
        val wanted = body.optString("id")
        val slug = wanted.removePrefix(LauncherEntries.SHORTCUT_PREFIX)
        return if (slug != wanted && Installation.isValidId(slug) && wanted !in store.shortcuts) wanted
        else store.newShortcutId(fields.name ?: slug)
    }

    private fun nameIn(item: SyncItem): String? = item.json()?.optJSONObject("fields")?.opt("name") as? String

    private fun slug(fields: EntryFields, id: String): String =
        Installation.slugifyLabel(fields.name ?: id.removePrefix(LauncherEntries.SHORTCUT_PREFIX)) ?: "icon"

    /** The same website, or the same command under the same name. */
    private fun sameTile(fields: EntryFields, item: SyncItem): Boolean {
        val theirs = EntryFields.fromJson(item.json()?.optJSONObject("fields") ?: return false)
        val a = fields.web
        val b = theirs.web
        if (a != null || b != null) return a != null && b != null && address(a.url) == address(b.url)
        return fields.exec == theirs.exec && fields.name.equals(theirs.name, ignoreCase = true)
    }

    private fun address(url: String) = url.trimEnd('/').lowercase()

    companion object {
        fun handles(key: String): Boolean = key.startsWith(SyncKey.TILE) || key.startsWith(SyncKey.CHANGE)

        /** The icons [items] name. */
        fun icons(items: Map<String, SyncItem>): Set<String> = items
            .filterKeys(::handles).values.mapNotNull { (it.json()?.opt("icon") as? String)?.ifEmpty { null } }.toSet()

        /** Scales, resolution and refresh rate fit one screen, so they stay on the device. */
        private fun synced(d: DisplaySettings?): DisplaySettings? =
            DisplaySettings(blurRecents = d?.blurRecents).takeUnless { it.isEmpty }

        private fun withDeviceOnly(theirs: DisplaySettings?, here: DisplaySettings?): DisplaySettings? =
            (here ?: DisplaySettings()).copy(blurRecents = theirs?.blurRecents).takeUnless { it.isEmpty }

        private fun deviceOnly(f: EntryFields) = EntryFields(display = withDeviceOnly(null, f.display))

        private fun body(fields: EntryFields, icon: String?): JSONObject = JSONObject().apply {
            put("fields", fields.copy(iconFile = null, display = synced(fields.display)).toJson())
            icon?.let { put("icon", it) }
        }

        private fun isEmpty(fields: EntryFields, icon: String?): Boolean =
            icon == null && fields.copy(iconFile = null, display = synced(fields.display)).isEmpty

        /** [a] with what only [b] has. */
        fun union(a: JSONObject, b: JSONObject): JSONObject {
            val out = JSONObject(a.toString())
            for (k in b.keys()) {
                val mine = b.get(k)
                val theirs = out.opt(k)
                if (theirs == null) out.put(k, mine)
                else if (theirs is JSONObject && mine is JSONObject) out.put(k, union(theirs, mine))
            }
            return out
        }
    }
}
