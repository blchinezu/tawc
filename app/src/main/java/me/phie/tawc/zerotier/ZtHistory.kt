package me.phie.tawc.zerotier

import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The ZeroTier screen's history: one JSON object per line in
 * `<filesDir>/zerotier/history.jsonl`, kept for [KEEP_MS]. Main thread
 * only.
 */
class ZtHistory(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    data class Entry(val time: Long, val text: String) {
        /** `2026-12-10 14:32`, always the 24-hour clock. */
        fun formatted(): String = "${FORMAT.get()!!.format(Date(time))}  $text"
    }

    fun add(text: String) {
        val now = clock()
        file.parentFile?.mkdirs()
        val line = JSONObject().put("t", now).put("text", text).toString()
        runCatching { file.appendText(line + "\n") }
        appended++
        if (appended >= TRIM_EVERY) {
            appended = 0
            trim(now)
        }
    }

    /** Newest first. */
    fun entries(): List<Entry> {
        val cutoff = clock() - KEEP_MS
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.mapNotNull { parse(it) }.filter { it.time >= cutoff }.reversed()
    }

    private fun trim(now: Long) {
        val cutoff = now - KEEP_MS
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        val kept = lines.filter { l -> parse(l)?.let { it.time >= cutoff } == true }
        if (kept.size != lines.size) runCatching { file.writeText(kept.joinToString("") { "$it\n" }) }
    }

    private var appended = 0

    companion object {
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        private const val TRIM_EVERY = 50

        private val FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        }

        private fun parse(line: String): Entry? = runCatching {
            val o = JSONObject(line)
            Entry(o.getLong("t"), o.getString("text"))
        }.getOrNull()
    }
}
