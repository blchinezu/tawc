package me.phie.tawc.sync

import me.phie.tawc.folders.RemoteFolder
import org.json.JSONObject

/**
 * A distro's remote folders against the items of the sync folder, one each
 * ([SyncKey.FOLDER] and its id). An item names the SSH tile by its key, as
 * the tile's entry id may be another one on each device. What comes from
 * elsewhere is only named here ([Result.wanted]): where programs see a
 * folder can't change while any run. Pure.
 */
class FolderSync(
    private val device: String,
    private val now: Long,
    /** When [RemoteFolder]s were last changed here. */
    private val editedAt: Long,
    /** The first time with this folder: both sides are put together and nothing goes. */
    private val joining: Boolean,
    /** The key of a tile here, and back. */
    private val tileKeys: Map<String, String>,
) {
    class Result(
        val items: Map<String, SyncItem>,
        val applied: Map<String, Applied>,
        /** What the distro is to have instead; null: it is as it should be. */
        val wanted: List<RemoteFolder>?,
        /** [applied] once it has that. */
        val then: Map<String, Applied>,
        /** Names, for the question before the first sync. */
        val added: List<String>,
        val sent: List<String>,
    )

    private val tileIds = tileKeys.entries.associate { (id, key) -> key to id }

    private fun body(f: RemoteFolder): String = Json.canonical(f.toJson().apply {
        remove("id")
        put("tile", tileKeys[f.tile] ?: f.tile)
    })

    private fun folderIn(key: String, item: SyncItem): RemoteFolder? {
        val o = JSONObject(item.data ?: return null).put("id", key.removePrefix(SyncKey.FOLDER))
        val f = RemoteFolder.fromJson(o) ?: return null
        return f.copy(tile = tileIds[f.tile] ?: f.tile)
    }

    fun merge(before: List<RemoteFolder>, items: Map<String, SyncItem>, applied: Map<String, Applied>, remote: Map<String, SyncItem>): Result {
        val mine = LinkedHashMap(items.filterKeys(::handles))
        val done = HashMap(applied.filterKeys(::handles))
        val theirs = remote.filterKeys(::handles)
        val sent = ArrayList<String>()
        var list = before

        if (joining) {
            // Set up on both by hand: the other devices' one stays.
            val places = theirs.mapNotNull { (k, i) -> folderIn(k, i)?.let { k to it.at } }
            list = list.filter { f -> places.none { (k, at) -> at == f.at && k != SyncKey.FOLDER + f.id } }
        }

        // Changes made here.
        for (f in list) {
            val key = SyncKey.FOLDER + f.id
            val text = body(f)
            val hash = Json.hash(text)
            if (done[key]?.hash == hash) continue
            val newest = listOfNotNull(mine[key], theirs[key]).maxByOrNull { it.version }
            // The same there already: the last look was cut off. And what both have when they join is theirs.
            if (newest != null && !newest.deleted && (newest.data == text || joining)) {
                mine[key] = newest
                done[key] = Applied(version = newest.version.takeIf { newest.data == text }, hash = hash)
                continue
            }
            val item = SyncItem(SyncItem.stamp(if (joining) now else editedAt, if (joining) newest else mine[key]), device, text)
            mine[key] = item
            done[key] = Applied(version = item.version, hash = hash)
            sent += f.name
        }
        for ((key, a) in done.toMap()) {
            if (!a.here || list.any { SyncKey.FOLDER + it.id == key }) continue
            val item = SyncItem(SyncItem.stamp(editedAt, mine[key]), device, null)
            mine[key] = item
            done[key] = Applied(version = item.version)
        }

        // Changes from elsewhere.
        for ((key, item) in theirs) if (item.newerThan(mine[key])) mine[key] = item
        // Two of one place, made on two devices: all of them keep the newer one.
        val live = mine.mapNotNull { (key, item) -> folderIn(key, item)?.let { Triple(key, item, it) } }
        for (same in live.groupBy { it.third.at }.values) {
            for ((key, item) in same.sortedByDescending { it.second.version }.drop(1)) mine[key] = SyncItem(SyncItem.stamp(now, item), device, null)
        }
        val then = HashMap(done)
        val added = ArrayList<String>()
        val next = list.toMutableList()
        for ((key, item) in mine) {
            if (done[key]?.version == item.version) continue
            val i = next.indexOfFirst { SyncKey.FOLDER + it.id == key }
            if (item.deleted) {
                if (i >= 0) next.removeAt(i) else done[key] = Applied(version = item.version)
                then[key] = Applied(version = item.version)
                continue
            }
            // Of a newer TAWC, or more than fit: passed on, and looked at again.
            val f = folderIn(key, item) ?: continue
            if (i >= 0) next[i] = f else if (next.count { k -> mine[SyncKey.FOLDER + k.id]?.deleted != true } < RemoteFolder.MAX) {
                next += f
                added += f.name
            } else continue
            then[key] = Applied(version = item.version, hash = Json.hash(body(f)))
        }
        // A tile that came later than its folder.
        val known = next.map { f -> tileIds[f.tile]?.let { f.copy(tile = it) } ?: f }
        return Result(mine, done, known.takeIf { it != before }, then, added, sent)
    }

    companion object {
        fun handles(key: String): Boolean = key.startsWith(SyncKey.FOLDER)
    }
}
