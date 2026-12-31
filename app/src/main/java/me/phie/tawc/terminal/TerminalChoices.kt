package me.phie.tawc.terminal

import org.json.JSONObject

/**
 * How a tile's terminal window looks ([me.phie.tawc.launcher.EntryFields.term]).
 * Null: as the level above has it, the Terminal tile and for [hideBars] and
 * [keepScreenOn] the distro and all of TAWC (notes/levels.md); then the
 * default ([TerminalLook]).
 */
data class TerminalChoices(
    /** The row of keys below the terminal. */
    val keysBar: Boolean? = null,
    /** Android's status and navigation bars are hidden. */
    val hideBars: Boolean? = null,
    val keepScreenOn: Boolean? = null,
    /** The window stays when what ran in it ended. */
    val keepOpen: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == TerminalChoices()

    fun toJson(): JSONObject = JSONObject().apply {
        keysBar?.let { put("keysBar", it) }
        hideBars?.let { put("hideBars", it) }
        keepScreenOn?.let { put("keepScreenOn", it) }
        keepOpen?.let { put("keepOpen", it) }
    }

    companion object {
        fun fromJson(o: JSONObject?): TerminalChoices? {
            if (o == null) return null
            fun bool(key: String) = o.opt(key) as? Boolean
            return TerminalChoices(bool("keysBar"), bool("hideBars"), bool("keepScreenOn"), bool("keepOpen")).takeUnless { it.isEmpty }
        }
    }
}

/** [TerminalChoices] with every choice made. */
data class TerminalLook(
    val keysBar: Boolean = true,
    val hideBars: Boolean = false,
    val keepScreenOn: Boolean = false,
    val keepOpen: Boolean = false,
) {
    companion object {
        /** [layers] from the strongest to the weakest: the tile's, the Terminal tile's, the distro's, that of all of TAWC. */
        fun of(vararg layers: TerminalChoices?): TerminalLook {
            val default = TerminalLook()
            fun pick(value: (TerminalChoices) -> Boolean?) = layers.firstNotNullOfOrNull { it?.let(value) }
            return TerminalLook(
                pick { it.keysBar } ?: default.keysBar,
                pick { it.hideBars } ?: default.hideBars,
                pick { it.keepScreenOn } ?: default.keepScreenOn,
                pick { it.keepOpen } ?: default.keepOpen,
            )
        }
    }
}
