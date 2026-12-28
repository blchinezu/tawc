package me.phie.tawc.sync

import org.json.JSONObject

/**
 * Apps, packages and repositories: what is installed here against the items
 * of the sync folder. Pure. Unlike a tile, an app isn't put in place by the
 * merge: that leaves [jobs] for [SyncInstalls].
 */
class AppSync(
    private val device: String,
    private val now: Long,
    /** The first time with this folder: nothing goes on either side. */
    private val joining: Boolean,
    /** This distro's `Distro.key`: only the packages and repos of its kind matter here. */
    private val distro: String,
) {
    data class Job(val key: String, val item: SyncItem, val before: Applied?) {
        val install: Boolean get() = !item.deleted
        val name: String get() = SyncKey.nameOf(key)
        val isApp: Boolean get() = key.startsWith(SyncKey.APP)
        val isPackage: Boolean get() = key.startsWith(SyncKey.PACKAGE)
        val isRepo: Boolean get() = key.startsWith(SyncKey.REPO)
    }

    class Result(
        val items: Map<String, SyncItem>,
        val applied: Map<String, Applied>,
        /** Keys that went out from here. */
        val sent: List<String>,
        /** To install, remove or write here. */
        val jobs: List<Job>,
    )

    /**
     * [here]: what is here now, with its data. [asked]: whether the user
     * removed what is gone, rather than an upgrade or an accident.
     */
    fun merge(
        here: Map<String, String>,
        asked: (key: String) -> Boolean,
        items: Map<String, SyncItem>,
        applied: Map<String, Applied>,
        remote: Map<String, SyncItem>,
    ): Result {
        fun handles(key: String) = SyncKey.isInstallable(key, distro)
        val mine = LinkedHashMap(items.filterKeys(::handles))
        val done = HashMap(applied.filterKeys(::handles))
        val theirs = remote.filterKeys(::handles)
        val sent = ArrayList<String>()

        fun publish(key: String, data: String?) {
            val before = if (joining) theirs[key] ?: mine[key] else mine[key]
            val item = SyncItem(SyncItem.stamp(now, before), device, data)
            mine[key] = item
            done[key] = Applied(version = item.version, hash = data?.let(::hashOf))
            sent += key
        }

        for ((key, data) in here) {
            val a = done[key]
            val hash = hashOf(data)
            if (a != null && a.hash == hash) continue
            val known = (if (joining) theirs[key] else mine[key])?.takeIf { !it.deleted }
            when {
                // Another device's, installed here by now. A repo written otherwise is written again.
                a?.here != true && known != null -> {
                    mine[key] = known
                    done[key] = Applied(version = known.version.takeIf { hashOf(known.data!!) == hash }, hash = hash)
                }
                a?.here == true && !joining && mine[key]?.deleted == true -> {}  // To be removed.
                else -> publish(key, data)
            }
        }
        for ((key, a) in done.toMap()) {
            if (!a.here || key in here) continue
            if (mine[key]?.deleted == false && asked(key)) publish(key, null) else done[key] = a.copy(hash = null)
        }
        for ((key, item) in theirs) if (item.newerThan(mine[key])) mine[key] = item

        val jobs = ArrayList<Job>()
        for ((key, item) in mine) {
            val a = done[key]
            val there = if (item.deleted) a?.here != true else a?.hash == hashOf(item.data!!)
            when {
                there -> if (a?.version != item.version || a.outcome != null) done[key] = Applied(version = item.version, hash = a?.hash)
                a?.version != item.version || a.outcome != null -> jobs += Job(key, item, a)
            }
        }
        return Result(mine, done, sent, jobs)
    }

    companion object {
        /**
         * What tells one version of an app or repository from another. Of
         * pacman's keys only that there are some: which and in what order is
         * each device's own, and none ever goes.
         */
        fun hashOf(data: String): String {
            val o = JSONObject(data)
            if (o.opt("keys") is String) o.put("keys", true)
            return Json.hash(Json.canonical(o))
        }
    }
}
