package me.phie.tawc.battery

import android.content.Context
import android.util.Log
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import org.json.JSONArray
import org.json.JSONException
import kotlin.concurrent.thread

/** Which apps other apps play or record through, asked of the distro's PipeWire. */
internal object SoundDevices {
    private const val TIMEOUT_MS = 3_000L

    /** One of [pids] offers a device (Easy Effects). Null if PipeWire doesn't say. */
    fun offeredBy(context: Context, installId: String, pids: Set<Int>): Boolean? = try {
        dump(context, installId)?.let { owners(it) }?.any { it in pids }
    } catch (t: Throwable) {
        Log.w("tawc", "battery: asking PipeWire failed", t)
        null
    }

    private fun dump(context: Context, installId: String): String? {
        val store = InstallationStore(context)
        val inst = store.load(installId) ?: return null
        val method = InstallationMethod.forKey(context, inst.method) ?: return null
        val proc = method.startInside(store.rootfsDir(installId).absolutePath, "exec pw-dump 2>/dev/null")
        runCatching { proc.outputStream.close() }
        var text: String? = null
        val reader = thread(name = "tawc-pw-dump", isDaemon = true) {
            text = runCatching { proc.inputStream.bufferedReader().readText() }.getOrNull()
        }
        reader.join(TIMEOUT_MS)
        if (reader.isAlive) {
            Log.w("tawc", "battery: PipeWire didn't answer in time")
            proc.destroyForcibly()
            return null
        }
        // Not the exit code: Android can take a while to notice an exit.
        return text
    }

    /** Pids behind the audio devices in `pw-dump`'s output; null if it isn't one. */
    internal fun owners(dump: String): Set<Int>? {
        val objects = try {
            JSONArray(dump)
        } catch (_: JSONException) {
            return null
        }
        val clients = HashMap<Int, Int>()
        val devices = ArrayList<Int>()
        for (i in 0 until objects.length()) {
            val o = objects.optJSONObject(i) ?: continue
            val props = o.optJSONObject("info")?.optJSONObject("props") ?: continue
            when (o.optString("type").substringAfterLast(':')) {
                "Client" -> clients[o.optInt("id")] = props.optInt("pipewire.sec.pid")
                // "Stream/Output/Audio" is an app that merely plays.
                "Node" -> if (props.optString("media.class").startsWith("Audio/")) devices += props.optInt("client.id", -1)
            }
        }
        return devices.mapNotNullTo(HashSet()) { clients[it] }
    }
}
