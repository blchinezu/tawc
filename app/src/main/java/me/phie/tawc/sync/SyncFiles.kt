package me.phie.tawc.sync

import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONObject
import java.io.File

/**
 * `<distros>/<id>/sync/`: a distro's [SyncConfig] and [SyncState]. Next to
 * the rootfs, so an export leaves it out and deleting the distro takes it.
 */
class SyncFiles(private val dir: File) {
    private val config = File(dir, "config.json")
    private val state = File(dir, "state.json")
    private val next = File(dir, "state.next.json")

    fun config(): SyncConfig? = runCatching { SyncConfig.fromJson(config.readText()) }.getOrNull()

    fun save(c: SyncConfig) = write(config, c.toJson())

    /**
     * Null before the first sync. [entries]: the launcher store's file, which
     * says whether what [ahead] announced was still written.
     */
    fun state(entries: File): SyncState? {
        if (next.isFile) {
            val o = runCatching { JSONObject(next.readText()) }.getOrNull()
            val written = runCatching { Json.hash(entries.readText()) }.getOrNull()
            val text = o?.optJSONObject("state")?.toString()
            if (text != null && written != null && o.optString("entries") == written) write(state, text)
            next.delete()
        }
        return runCatching { SyncState.fromJson(state.readText()) }.getOrNull()
    }

    fun save(s: SyncState) {
        write(state, s.toJson())
        next.delete()
    }

    /**
     * [s] goes with the launcher store [entries], which is written right
     * after. Cut off in between, a tile from elsewhere would otherwise look
     * like one the user made or deleted here.
     */
    fun ahead(s: SyncState, entries: String) =
        write(next, JSONObject().put("entries", Json.hash(entries)).put("state", JSONObject(s.toJson())).toString())

    /** Sync starts over with the next pass. */
    fun forget() {
        state.delete()
        next.delete()
    }

    private fun write(f: File, text: String) {
        dir.mkdirs()
        atomicWriteText(f, text)
    }
}
