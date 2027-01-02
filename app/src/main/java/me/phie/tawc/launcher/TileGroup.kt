package me.phie.tawc.launcher

import android.content.Context
import me.phie.tawc.R

/** A group of tiles on Apps (notes/home.md, "Groups"). */
data class TileGroup(
    /** A [Kind]'s, or made up for one of the user's own. */
    val id: String,
    /** Null: [Kind.title]. */
    val name: String? = null,
) {
    /** Null: one of the user's own. */
    val kind: Kind? get() = Kind.fromId(id)
    val own: Boolean get() = kind == null

    fun title(context: Context): String = name ?: kind?.let { context.getString(it.title) } ?: id

    /** The groups that are always there, for every tile that isn't in one of the user's own. */
    enum class Kind(val id: String, val title: Int) {
        WEBSITES("websites", R.string.apps_websites),
        PROGRAMS("programs", R.string.apps_programs),
        TERMINALS("terminals", R.string.apps_terminals);

        companion object {
            fun of(e: LauncherEntry): Kind = when {
                e.web != null -> WEBSITES
                e.terminal -> TERMINALS
                else -> PROGRAMS
            }

            fun fromId(id: String): Kind? = entries.firstOrNull { it.id == id }
        }
    }

    companion object {
        const val NAME_LENGTH = 40

        /** Before any was made, moved or renamed. */
        val USUAL = Kind.entries.map { TileGroup(it.id) }

        fun cleanName(typed: String): String? = typed.trim().take(NAME_LENGTH).trim().ifEmpty { null }

        fun sameName(a: String?, b: String?): Boolean = a != null && b != null && nameKey(a) == nameKey(b)

        fun nameKey(name: String): String = name.trim().lowercase()

        /**
         * [groups] as in [order], with every [Kind]. One of the user's own that
         * [order] doesn't have comes first, as a new one does; the same on every device.
         */
        fun arranged(groups: List<TileGroup>, order: List<String>): List<TileGroup> {
            val all = (USUAL + groups).associateBy { it.id }
            val known = order.distinct().mapNotNull { all[it] }
            val rest = all.values - known.toSet()
            return rest.filter { it.own }.sortedBy { it.id } + known + rest.filter { !it.own }
        }

        /** The id of the group [e] is in. */
        fun of(e: LauncherEntry, groups: List<TileGroup>): String = groups.firstOrNull { it.own && it.id == e.group }?.id ?: Kind.of(e).id

        /** What Apps shows: every group with its tiles. Without any, only the user's own stay. */
        fun split(entries: List<LauncherEntry>, groups: List<TileGroup>): List<Pair<TileGroup, List<LauncherEntry>>> {
            val own = groups.filter { it.own }.mapTo(HashSet()) { it.id }
            val tiles = entries.groupBy { e -> e.group?.takeIf { it in own } ?: Kind.of(e).id }
            return groups.map { it to tiles[it.id].orEmpty() }.filter { (g, of) -> g.own || of.isNotEmpty() }
        }
    }
}
