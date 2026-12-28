package me.phie.tawc.debloat

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The public list of Android apps and how safe removing them is, from
 * Universal Android Debloater Next Generation (GPL-3.0). Downloaded when
 * the debloater opens and the copy is older than [MAX_AGE_MS]; without one
 * the apps are listed unrated.
 */
object DebloatList {
    private const val TAG = "tawc"
    private const val LIST_URL =
        "https://raw.githubusercontent.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/main/resources/assets/uad_lists.json"
    private const val MAX_AGE_MS = 7 * 24 * 3600_000L
    private const val MAX_BYTES = 16 * 1024 * 1024

    /** Fewer than this isn't the list (it had 5417 in December 2026). */
    private const val MIN_ENTRIES = 1000

    data class Entry(val rating: AndroidApp.Rating, val description: String, val neededBy: List<String>)

    private var stamp = 0L
    private var entries: Map<String, Entry>? = null

    private fun file(context: Context) = File(context.filesDir, "debloater/list.json")

    /** The copy on the device, or null. Blocking. */
    @Synchronized
    fun cached(context: Context): Map<String, Entry>? {
        val f = file(context)
        if (!f.isFile) return null
        if (entries == null || stamp != f.lastModified()) {
            entries = runCatching { parse(f.readText()) }.onFailure { Log.w(TAG, "debloater: bad list", it) }.getOrNull()
            stamp = f.lastModified()
        }
        return entries
    }

    fun isStale(context: Context): Boolean {
        val f = file(context)
        return !f.isFile || System.currentTimeMillis() - f.lastModified() !in 0..MAX_AGE_MS
    }

    /** Fetch the list; the old copy stays when that fails. Blocking. */
    fun download(context: Context) {
        val conn = (URL(LIST_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
        }
        val text = try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            conn.inputStream.use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IOException("too long")
                }
                out.toString("UTF-8")
            }
        } finally {
            conn.disconnect()
        }
        if (parse(text).size < MIN_ENTRIES) throw IOException("not the list")
        val f = file(context)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".new")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) throw IOException("can't write ${f.name}")
    }

    /** `{"<package>": {"removal": "...", "description": "...", "neededBy": [...]}}` */
    fun parse(json: String): Map<String, Entry> {
        val o = JSONObject(json)
        val out = HashMap<String, Entry>(o.length() * 2)
        for (pkg in o.keys()) {
            val e = o.optJSONObject(pkg) ?: continue
            out[pkg] = Entry(
                AndroidApp.Rating.of(e.optString("removal")),
                e.optString("description").trim(),
                e.optJSONArray("neededBy")?.strings().orEmpty(),
            )
        }
        return out
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }
}
