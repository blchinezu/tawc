package me.phie.tawc.shortcuts

import android.content.Context
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A shortcut of a program. [combo] null: the user doesn't want one. */
internal data class Shortcut(val id: String, val about: String, val combo: KeyCombo?)

/** What the user allowed the program [name] (as in `/proc/<pid>/comm`). */
internal data class ProgramKeys(
    val name: String,
    val shortcuts: List<Shortcut> = emptyList(),
    /** It may type into the other windows of its distro. */
    val types: Boolean = false,
    /** It may know where the phone is (notes/location.md). Null: the user wasn't asked yet. */
    val location: Boolean? = null,
) {
    /** With [new] in place of those with the same id. */
    fun with(new: List<Shortcut>): ProgramKeys =
        copy(shortcuts = shortcuts.filter { old -> new.none { it.id == old.id } } + new)
}

/** All programs of a distro that asked. Pure. */
internal data class DistroKeys(val programs: List<ProgramKeys> = emptyList()) {
    fun of(program: String): ProgramKeys = programs.firstOrNull { it.name == program } ?: ProgramKeys(program)

    fun with(program: ProgramKeys): DistroKeys = DistroKeys(
        programs.filter { it.name != program.name } + listOfNotNull(program.takeIf { it.shortcuts.isNotEmpty() || it.types || it.location != null }),
    )

    /** Whose keys [combo] are. */
    fun find(combo: KeyCombo): Pair<ProgramKeys, Shortcut>? =
        programs.firstNotNullOfOrNull { p -> p.shortcuts.firstOrNull { it.combo == combo }?.let { p to it } }

    fun toJson(): String = JSONObject().put("programs", JSONArray(programs.map { p ->
        JSONObject().put("name", p.name).put("types", p.types).putOpt("location", p.location).put("shortcuts", JSONArray(p.shortcuts.map { s ->
            JSONObject().put("id", s.id).put("about", s.about).also { o ->
                val c = s.combo ?: return@also
                o.put("key", c.key).put("ctrl", c.ctrl).put("alt", c.alt).put("shift", c.shift).put("meta", c.meta)
            }
        }))
    })).toString()

    companion object {
        /** Null if [text] isn't ours. */
        fun parse(text: String): DistroKeys? = runCatching {
            DistroKeys(JSONObject(text).getJSONArray("programs").objects().map { p ->
                ProgramKeys(p.getString("name"), p.getJSONArray("shortcuts").objects().map { s ->
                    Shortcut(s.getString("id"), s.optString("about"), if (!s.has("key")) null else KeyCombo(
                        s.getInt("key"), s.optBoolean("ctrl"), s.optBoolean("alt"), s.optBoolean("shift"), s.optBoolean("meta"),
                    ))
                }, p.optBoolean("types"), if (p.has("location")) p.getBoolean("location") else null)
            })
        }.getOrNull()

        private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
    }
}

/**
 * A distro's [DistroKeys], `<distros>/<id>/shortcuts.json`: beside the
 * rootfs, so neither exports nor sync carry a permission to another device.
 * Read for every key pressed with a modifier, hence kept in memory.
 */
internal class KeysStore(private val file: File) {
    private class Read(val stamp: Long, val size: Long, val keys: DistroKeys)

    fun load(): DistroKeys {
        // 0 while there is none, or none anymore.
        val stamp = file.lastModified()
        val size = file.length()
        cache[file.path]?.takeIf { it.stamp == stamp && it.size == size }?.let { return it.keys }
        val keys = if (stamp == 0L) null else runCatching { DistroKeys.parse(file.readText()) }.getOrNull()
        return (keys ?: DistroKeys()).also { cache[file.path] = Read(stamp, size, it) }
    }

    /** Saves what [change] makes of a program. */
    fun update(program: String, change: (ProgramKeys) -> ProgramKeys): Unit = synchronized(guard) {
        val old = load()
        val new = old.with(change(old.of(program)))
        if (new == old) return
        if (new.programs.isEmpty()) file.delete() else atomicWriteText(file, new.toJson())
        cache -= file.path
    }

    companion object {
        const val FILE = "shortcuts.json"
        private val guard = Any()
        private val cache = ConcurrentHashMap<String, Read>()

        fun of(context: Context, installId: String) =
            KeysStore(File(InstallationStore(context).installationDir(installId), FILE))
    }
}
