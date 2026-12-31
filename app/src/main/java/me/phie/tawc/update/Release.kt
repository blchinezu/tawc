package me.phie.tawc.update

import org.json.JSONException
import org.json.JSONObject

/** A published TAWC, as GitHub describes it. */
data class Release(
    val version: String,
    /** What is new, one line each. */
    val changes: List<String>,
    val url: String,
    val size: Long,
    /** Of the APK, in hex; empty when GitHub doesn't tell. */
    val sha256: String,
) {
    companion object {
        /** Also a build's own name for it: "2.1.0-apk-install-v8". */
        private val VERSION = Regex("""v?(\d+(?:\.\d+)*)(?:-.*)?""")
        private val DIGEST = Regex("sha256:([0-9a-fA-F]{64})")
        private val LINK = Regex("""\[([^]]*)]\([^)]*\)""")

        /** From GitHub's answer; null when there is no APK in it. */
        fun parse(json: String): Release? = try {
            val o = JSONObject(json)
            val assets = o.getJSONArray("assets")
            val apk = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.getString("name").endsWith(".apk") }
            val version = number(o.getString("tag_name"))
            val url = apk?.getString("browser_download_url").orEmpty()
            if (version == null || !url.startsWith("https://")) null
            else Release(
                version, changes(o.optString("body")), url, apk!!.getLong("size"),
                DIGEST.matchEntire(apk.optString("digest"))?.groupValues?.get(1)?.lowercase().orEmpty(),
            )
        } catch (_: JSONException) {
            null
        }

        /** The list in the release notes, without its markup; without a list, their lines. */
        fun changes(notes: String): List<String> {
            val lines = notes.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val items = lines.filter { it.startsWith("- ") || it.startsWith("* ") }.map { it.drop(2) }
            return items.ifEmpty { lines.map { it.trimStart('#', ' ') } }.map { plain(it) }.filter { it.isNotEmpty() }
        }

        private fun plain(markdown: String) = markdown.replace(LINK, "$1").replace("**", "").replace("`", "").trim()

        /** "2.1.0" of "v2.1.0" and "2.1.0-apk-install-v8"; null when it has none. */
        fun number(version: String): String? = VERSION.matchEntire(version)?.groupValues?.get(1)

        /** Whether [version] comes after [than]; false when either has no [number]. */
        fun isNewer(version: String, than: String): Boolean {
            val a = numbers(version) ?: return false
            val b = numbers(than) ?: return false
            for (i in 0 until maxOf(a.size, b.size)) {
                val d = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
                if (d != 0) return d > 0
            }
            return false
        }

        private fun numbers(version: String): List<Int>? =
            number(version)?.split('.')?.map { it.toIntOrNull() ?: return null }
    }
}
