package me.phie.tawc.sync

import me.phie.tawc.zerotier.ZtNetwork
import org.json.JSONArray
import org.json.JSONObject

/**
 * A distro's ZeroTier networks as one item ([SyncKey.ZEROTIER]), so that
 * replacing one never leaves it without. Its data: `networks`, each as
 * [ZtNetwork.synced]. Which distros a network is linked to is each device's
 * own; so are its node and what is connected. Pure.
 */
object ZtSync {
    class Result(
        val item: SyncItem?,
        val applied: Applied?,
        /** The networks this distro is to have, when they aren't yet as they should be. */
        val wanted: List<ZtNetwork>?,
        val sent: Boolean,
    )

    /** [networks]: those linked to the distro here. */
    fun merge(
        networks: List<ZtNetwork>,
        item: SyncItem?,
        applied: Applied?,
        remote: SyncItem?,
        device: String,
        now: Long,
        joining: Boolean,
    ): Result {
        val hash = hash(networks)
        var mine = item
        var done = applied
        var sent = false
        fun publish(list: List<ZtNetwork>) {
            mine = SyncItem(SyncItem.stamp(now, if (joining) remote ?: item else item), device, data(list))
            sent = true
        }
        if (done?.here != true) {
            val theirs = remote?.takeIf { joining && !it.deleted }?.let(::networksIn)
            if (theirs != null) {
                val both = union(theirs, networks)
                if (hash(both) == hash(theirs)) mine = remote else publish(both)
                done = Applied(version = mine!!.version.takeIf { hash(both) == hash }, hash = hash)
            } else if (networks.isNotEmpty()) {
                publish(networks)
                done = Applied(version = mine!!.version, hash = hash)
            }
        } else if (done.hash != hash) {
            publish(networks)
            done = Applied(version = mine!!.version, hash = hash)
        }
        if (remote != null && remote.newerThan(mine)) mine = remote
        val current = mine ?: return Result(null, done, null, false)
        if (done?.version == current.version) return Result(current, done, null, sent)
        val wanted = networksIn(current)
        if (hash(wanted) == hash) return Result(current, Applied(version = current.version, hash = hash), null, sent)
        return Result(current, done, wanted, sent)
    }

    /** [Applied] once [networks] are what the distro has, for the version of [item]. */
    fun appliedNow(networks: List<ZtNetwork>, item: SyncItem) = Applied(version = item.version, hash = hash(networks))

    /** What giving [distroId] the networks [wanted] does to this device's [current] list. */
    data class Plan(
        val next: List<ZtNetwork>,
        val added: List<ZtNetwork>,
        /** No distro of this device uses them any more. */
        val removed: List<ZtNetwork>,
        /** The distro went out through a network with everything, and now doesn't. */
        val endsRouteAll: Boolean,
        /** Distros linked to a network that changes: nothing may run in them meanwhile. */
        val distros: Set<String>,
    )

    fun plan(current: List<ZtNetwork>, distroId: String, wanted: List<ZtNetwork>): Plan {
        val byId = wanted.associateBy { it.id }
        val distros = HashSet<String>()
        val removed = ArrayList<ZtNetwork>()
        val next = ArrayList<ZtNetwork>()
        for (n in current) {
            val w = byId[n.id]
            val new = when {
                w != null -> n.copy(
                    name = n.name.ifEmpty { w.name }, routeAll = w.routeAll, share = w.share, autoDisconnect = w.autoDisconnect,
                    blockAndo = w.blockAndo, offOnWifi = w.offOnWifi, distros = n.distros + distroId,
                )
                distroId in n.distros -> n.copy(distros = n.distros - distroId)
                else -> n
            }
            if (new != n) distros += n.distros + distroId
            if (new.distros.isEmpty() && n.distros.isNotEmpty()) removed += n else next += new
        }
        val added = wanted.filter { w -> current.none { it.id == w.id } }.map { it.copy(distros = setOf(distroId), waiting = true) }
        if (added.isNotEmpty()) distros += distroId
        return Plan(
            next = next + added,
            added = added,
            removed = removed,
            endsRouteAll = current.any { it.routeAll && distroId in it.distros } &&
                (next + added).none { it.routeAll && distroId in it.distros },
            distros = distros,
        )
    }

    /** Both sides' networks; for one both have, and for which routes everything, [theirs] count. */
    private fun union(theirs: List<ZtNetwork>, mine: List<ZtNetwork>): List<ZtNetwork> {
        val all = theirs.any { it.routeAll }
        return theirs + mine.filter { m -> theirs.none { it.id == m.id } && !(all && m.routeAll) }
    }

    private fun data(networks: List<ZtNetwork>): String =
        Json.canonical(JSONObject().put("networks", JSONArray(networks.sortedBy { it.id }.map { it.synced() })))

    /** Without the names: those come from each network itself, sooner or later. */
    private fun hash(networks: List<ZtNetwork>): String = Json.hash(data(networks.map { it.copy(name = "") }))

    fun networksIn(item: SyncItem): List<ZtNetwork> {
        val list = item.json()?.optJSONArray("networks") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i -> list.optJSONObject(i)?.let(ZtNetwork::fromJson) }
            .map { it.copy(distros = emptySet(), waiting = false) }.distinctBy { it.id }
    }
}
