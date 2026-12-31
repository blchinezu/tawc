package me.phie.tawc.levels

import me.phie.tawc.PointerEmulation
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.KeyboardButtonMode
import me.phie.tawc.launcher.StartFullscreen
import me.phie.tawc.terminal.TerminalChoices
import org.json.JSONObject

/**
 * How programs start and take input, as one level has it (notes/levels.md):
 * all of TAWC ([me.phie.tawc.Settings.everywhere]), a distro
 * ([me.phie.tawc.install.Installation.run]) or a tile, which stores the same as
 * single fields ([of]). Null: not set there, so the level above counts.
 */
data class RunChoices(
    /** For all of TAWC and a distro a driver; a tile can also have Vulkan. */
    val graphics: GraphicsChoice? = null,
    val pointer: PointerEmulation? = null,
    val penAsMouse: Boolean? = null,
    val keyboardButton: KeyboardButtonMode? = null,
    val fullscreen: StartFullscreen? = null,
    val keepScreenOn: Boolean? = null,
    val keyboardAtStart: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == RunChoices()

    /** The graphics driver fits one device's GPU, so it stays there. */
    val synced: RunChoices get() = copy(graphics = null)

    /** These, but what is [synced] as [theirs] has it. */
    fun withSynced(theirs: RunChoices?): RunChoices = (theirs ?: RunChoices()).copy(graphics = graphics)

    /** The same for a terminal window, which has only these two. */
    fun asTerminal(): TerminalChoices? =
        TerminalChoices(hideBars = fullscreen?.let { it != StartFullscreen.OFF }, keepScreenOn = keepScreenOn).takeUnless { it.isEmpty }

    fun toJson(): JSONObject = JSONObject().apply {
        graphics?.let { put("graphics", it.key) }
        pointer?.let { put("pointer", it.key) }
        penAsMouse?.let { put("pen", penKey(it)) }
        keyboardButton?.let { put("keyboardButton", it.key) }
        fullscreen?.let { put("fullscreen", it.key) }
        keepScreenOn?.let { put("keepScreenOn", it) }
        keyboardAtStart?.let { put("keyboardAtStart", it) }
    }

    companion object {
        const val PEN_MOUSE = "mouse"
        const val PEN_FINGER = "finger"

        fun penKey(asMouse: Boolean) = if (asMouse) PEN_MOUSE else PEN_FINGER

        fun penAsMouse(key: String?): Boolean? = when (key) {
            PEN_MOUSE -> true
            PEN_FINGER -> false
            else -> null
        }

        /** Values this build can't use are dropped: the level above counts. */
        fun fromJson(o: JSONObject?): RunChoices? {
            if (o == null) return null
            fun str(key: String) = o.opt(key) as? String
            return RunChoices(
                graphics = GraphicsChoice.fromKeyOrNull(str("graphics")),
                pointer = PointerEmulation.fromKeyOrNull(str("pointer")),
                penAsMouse = penAsMouse(str("pen")),
                keyboardButton = KeyboardButtonMode.fromKeyOrNull(str("keyboardButton")),
                fullscreen = StartFullscreen.fromKeyOrNull(str("fullscreen")),
                keepScreenOn = o.opt("keepScreenOn") as? Boolean,
                keyboardAtStart = o.opt("keyboardAtStart") as? Boolean,
            ).takeUnless { it.isEmpty }
        }

        /** A tile's. Its old GPU checkbox isn't in here ([GraphicsChoice.of]). */
        fun of(f: EntryFields?): RunChoices = if (f == null) RunChoices() else RunChoices(
            graphics = GraphicsChoice.fromKeyOrNull(f.graphics),
            pointer = PointerEmulation.fromKeyOrNull(f.pointer),
            penAsMouse = penAsMouse(f.pen),
            keyboardButton = KeyboardButtonMode.fromKeyOrNull(f.keyboardButton),
            fullscreen = StartFullscreen.fromKeyOrNull(f.fullscreen),
            keepScreenOn = f.keepScreenOn,
            keyboardAtStart = f.keyboardAtStart,
        )

        /** What counts of [layers], from the strongest to the weakest. */
        fun merge(vararg layers: RunChoices?): RunChoices {
            fun <T> pick(value: (RunChoices) -> T?): T? = layers.firstNotNullOfOrNull { it?.let(value) }
            return RunChoices(
                pick { it.graphics }, pick { it.pointer }, pick { it.penAsMouse }, pick { it.keyboardButton },
                pick { it.fullscreen }, pick { it.keepScreenOn }, pick { it.keyboardAtStart },
            )
        }
    }
}
