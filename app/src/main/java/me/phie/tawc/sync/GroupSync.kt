package me.phie.tawc.sync

import me.phie.tawc.launcher.LauncherEntries
import me.phie.tawc.launcher.TileGroup
import org.json.JSONArray
import org.json.JSONObject

/**
 * The groups of Apps against the items of the sync folder: one for the name of
 * each ([SyncKey.GROUP] and its id; an automatic group has one once it was
 * renamed), and one for their order ([SyncKey.GROUPS]). What is in a group is
 * part of the tiles ([TileSync]). Pure; runs under the launcher store's lock,
 * before the tiles.
 */
class GroupSync(
    private val device: String,
    private val now: Long,
    /** When the store was last written. */
    private val editedAt: Long,
    /** The first time with this folder: both sides are put together and nothing goes. */
    private val joining: Boolean,
) {
    class Result(
        val store: LauncherEntries,
        val items: Map<String, SyncItem>,
        val applied: Map<String, Applied>,
        /** Groups that became part of another one of the same name: for the tiles that come after this. */
        val moved: Map<String, String>,
        /** Names, for the question before the first sync. */
        val added: List<String>,
        val sent: List<String>,
    )

    fun merge(before: LauncherEntries, items: Map<String, SyncItem>, applied: Map<String, Applied>, remote: Map<String, SyncItem>): Result {
        val mine = LinkedHashMap(items.filterKeys(::handles))
        val done = HashMap(applied.filterKeys(::handles))
        val theirs = remote.filterKeys(::handles)
        val added = ArrayList<String>()
        val sent = ArrayList<String>()
        val moved = LinkedHashMap<String, String>()
        // Empty: nobody has touched them here, so there is nothing to tell.
        var groups = if (before.groups.isEmpty()) emptyList() else before.allGroups
        val start = groups
        var store = before

        if (joining) {
            // Made on both by hand: it is the other devices' one, with the tiles of both.
            val there = theirs.mapNotNull { (k, i) -> ownIn(k, i) }.sortedBy { it.id }
            val same = groups.filter { g -> g.own && there.none { it.id == g.id } }
                .mapNotNull { g -> there.firstOrNull { TileGroup.sameName(it.name, g.name) }?.let { g.id to it.id } }.toMap()
            groups = groups.map { g -> same[g.id]?.let { g.copy(id = it) } ?: g }.distinctBy { it.id }
            store = store.regrouped(same)
        }

        // Changes made here.
        val locals = LinkedHashMap<String, String>()
        for (g in groups) g.name?.let { locals[SyncKey.GROUP + g.id] = nameBody(it) }
        if (groups.isNotEmpty()) locals[SyncKey.GROUPS] = orderBody(groups)
        for ((key, text) in locals) {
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
            nameIn(item)?.let { sent += it }
        }
        for ((key, a) in done.toMap()) {
            if (!a.here || key in locals) continue
            val item = SyncItem(SyncItem.stamp(editedAt, mine[key]), device, null)
            mine[key] = item
            done[key] = Applied(version = item.version)
        }

        // Changes from elsewhere.
        for ((key, item) in theirs) if (item.newerThan(mine[key])) mine[key] = item
        // Two of one name, made on two devices: all of them keep the same one.
        val live = mine.mapNotNull { (k, i) -> ownIn(k, i) }.groupBy { TileGroup.nameKey(it.name!!) }.mapValues { (_, same) -> same.sortedBy { it.id } }
        for (same in live.values) for (g in same.drop(1)) {
            val key = SyncKey.GROUP + g.id
            mine[key] = SyncItem(SyncItem.stamp(now, mine[key]), device, null)
            moved[g.id] = same.first().id
        }
        for ((key, item) in mine) {
            if (key == SyncKey.GROUPS || done[key]?.version == item.version) continue
            val id = key.removePrefix(SyncKey.GROUP)
            val have = groups.firstOrNull { it.id == id }
            if (item.deleted) {
                if (have?.own == true) {
                    // Another device put it together with one of the same name.
                    live[TileGroup.nameKey(have.name.orEmpty())]?.firstOrNull()?.takeIf { it.id != id }?.let { moved[id] = it.id }
                    groups = groups - have
                } else if (have != null) {
                    groups = groups.map { if (it.id == id) TileGroup(id) else it }
                }
                done[key] = Applied(version = item.version)
                continue
            }
            // Of a newer TAWC: passed on, and looked at again.
            val name = nameIn(item) ?: continue
            if (groups.isEmpty()) groups = before.allGroups
            groups = if (have != null || groups.any { it.id == id }) groups.map { if (it.id == id) TileGroup(id, name) else it } else groups + TileGroup(id, name)
            if (have == null) added += name
            done[key] = Applied(version = item.version, hash = Json.hash(nameBody(name)))
        }
        val order = mine[SyncKey.GROUPS]
        val ids = order?.let(::orderIn)
        if (ids != null) {
            groups = TileGroup.arranged(groups, ids)
            // With one the order doesn't have yet it isn't another order.
            done[SyncKey.GROUPS] = Applied(version = order.version, hash = Json.hash(orderBody(groups)))
        }
        if (groups != start) store = store.copy(groups = groups)
        return Result(store, mine, done, moved, added, sent)
    }

    private fun nameBody(name: String) = Json.canonical(JSONObject().put("name", name))

    private fun orderBody(groups: List<TileGroup>) = Json.canonical(JSONObject().put("order", JSONArray(groups.map { it.id })))

    private fun nameIn(item: SyncItem): String? = (item.json()?.opt("name") as? String)?.let(TileGroup::cleanName)

    private fun orderIn(item: SyncItem): List<String>? = item.json()?.optJSONArray("order")?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String } }

    /** One of the user's own. */
    private fun ownIn(key: String, item: SyncItem): TileGroup? =
        if (!key.startsWith(SyncKey.GROUP)) null else nameIn(item)?.let { TileGroup(key.removePrefix(SyncKey.GROUP), it) }?.takeIf { it.own }

    companion object {
        fun handles(key: String): Boolean = key == SyncKey.GROUPS || key.startsWith(SyncKey.GROUP)
    }
}
