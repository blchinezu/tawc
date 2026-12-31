package me.phie.tawc.install

import android.content.Context
import android.util.Log
import me.phie.tawc.ui.Mix

/**
 * What tells the distros apart: on their badge, page, notification and lock.
 * No orange, which is for actions, and no red, which is for what deletes.
 */
enum class DistroColor(val key: String, private val onLight: Int, private val onDark: Int) {
    BLUE("blue", 0xFF2C67D3.toInt(), 0xFF7BA6F5.toInt()),
    GREEN("green", 0xFF19774F.toInt(), 0xFF5FC79A.toInt()),
    PLUM("plum", 0xFFA83A78.toInt(), 0xFFE68ABB.toInt()),
    GOLD("gold", 0xFF856000.toInt(), 0xFFE0B04A.toInt()),
    VIOLET("violet", 0xFF6B4BC4.toInt(), 0xFFB29BF2.toInt()),
    TEAL("teal", 0xFF0B717C.toInt(), 0xFF5CC4CF.toInt()),
    MOSS("moss", 0xFF62690F.toInt(), 0xFFB5BC62.toInt()),
    SLATE("slate", 0xFF4F5B6B.toInt(), 0xFFA9B5C6.toInt());

    /** [main] under a letter in the page's color, [soft] behind text in [ink]. */
    data class Tones(val main: Int, val soft: Int, val ink: Int)

    fun tones(dark: Boolean, black: Boolean): Tones = when {
        black -> Tones(onDark, Mix.of(BLACK, onDark, 0.16f), Mix.of(onDark, WHITE, 0.6f))
        dark -> Tones(onDark, Mix.of(DARK, onDark, 0.18f), Mix.of(onDark, WHITE, 0.6f))
        else -> Tones(onLight, Mix.of(WHITE, onLight, 0.15f), Mix.of(onLight, BLACK, 0.32f))
    }

    companion object {
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val BLACK = 0xFF000000.toInt()
        private const val DARK = 0xFF141518.toInt()

        fun fromKeyOrNull(key: String?): DistroColor? = entries.firstOrNull { it.key == key }

        fun of(inst: Installation): DistroColor = fromKeyOrNull(inst.color) ?: entries[Math.floorMod(inst.id.hashCode(), entries.size)]

        /** The first one that is least used by [taken]. */
        fun next(taken: Collection<DistroColor>): DistroColor = entries.minBy { c -> taken.count { it == c } }
    }
}

/** Gives every distro without a color one that the others don't have. */
object DistroColors {
    @Volatile private var done = false

    /** Blocking; does nothing once all have one. New installs ask again ([again]). */
    fun assign(context: Context) {
        if (done) return
        val store = InstallationStore(context)
        val all = store.list()
        val taken = all.mapNotNullTo(ArrayList()) { DistroColor.fromKeyOrNull(it.color) }
        var left = false
        for (inst in all.sortedBy { it.installedAtMillis }) {
            if (DistroColor.fromKeyOrNull(inst.color) != null) continue
            val color = DistroColor.next(taken)
            val saved = runCatching {
                store.update(inst.id) { now ->
                    if (now.color != null || now.state != Installation.State.READY) null else now.copy(color = color.key)
                }
            }.onFailure { Log.w("tawc", "color of ${inst.id}: $it") }.getOrNull()
            if (saved != null) taken += color else left = true
        }
        done = !left
    }

    fun again() {
        done = false
    }
}
