package me.phie.tawc.battery

import org.json.JSONArray
import org.json.JSONObject

/**
 * What Firefox or Zen says about its windows ([BrowserLink]): which process
 * shows which page of which window. The numbers are the browser's own.
 * [inUse]: one of the pages is. With a single window [pages] is empty.
 */
data class BrowserReport(val windows: List<Window>, val pages: List<Page>, val inUse: Boolean = false) {
    /** [site]: the id of the website tile it belongs to; empty for a normal
     *  window. [hidden]: the browser noticed that nothing of it is on screen. */
    data class Window(val key: Int, val site: String, val hidden: Boolean)

    /**
     * A page or a frame in one. [window]: 0 if it isn't known. Pages of one
     * [group] can reach into each other (a sign-in window and its opener),
     * those of one [origin] share storage and locks. [inUse]: its tab plays
     * sound, has a call, a camera, a microphone or a floating video.
     */
    data class Page(val window: Int, val pid: Int, val group: Long, val origin: Int, val inUse: Boolean)

    companion object {
        /** Null for anything else than a report. */
        fun parse(line: String): BrowserReport? = runCatching {
            val o = JSONObject(line)
            fun rows(key: String) = o.getJSONArray(key).let { a -> List(a.length()) { a.getJSONArray(it) } }
            fun JSONArray.on(i: Int) = optBoolean(i, false)
            BrowserReport(
                rows("windows").map { Window(it.getInt(0), it.getString(1), it.on(2)) },
                rows("pages").map { Page(it.getInt(0), it.getInt(1), it.getLong(2), it.getInt(3), it.on(4)) },
                o.optBoolean("inUse", false),
            )
        }.getOrNull()

        /** The window whose reload the browser has dealt with, or null. */
        fun reloaded(line: String): Int? =
            Regex("""\{"reloaded":(\d{1,9})\}""").matchEntire(line)?.groupValues?.get(1)?.toInt()
    }
}

/**
 * Pausing single windows of a browser (notes/battery.md "Single windows of a
 * browser"). All windows of a browser share its main process, but each page
 * has one of its own. Pure; [AppPower] gathers the facts and acts.
 */
object BrowserPages {
    /**
     * Which browser windows count as visible. [sites]: Android's word for the
     * windows of website tiles, by entry id. Normal windows can't be told
     * apart from outside: of [normal] ones Android shows [normalVisible].
     * All of them or none is clear; for some, the browser's word counts,
     * unless it says of more than are hidden that they are.
     */
    fun visible(report: BrowserReport, sites: Map<String, Boolean>, normal: Int, normalVisible: Int): Set<Int> {
        val (plain, web) = report.windows.partition { it.site !in sites }
        val shown = web.filterTo(HashSet<BrowserReport.Window>()) { sites.getValue(it.site) }
        val believed = plain.count { it.hidden } <= normal - normalVisible
        shown += plain.filter {
            when {
                // Its window hasn't reached Android yet, or just left.
                it.site.isNotEmpty() || normal == 0 -> true
                normalVisible == 0 -> false
                else -> !believed || !it.hidden
            }
        }
        return shown.mapTo(HashSet()) { it.key }
    }

    /**
     * Whether a page of [window] is in use, or a window of [visible] is linked
     * to it: the one that opened a sign-in window waits for its answer.
     */
    fun inUse(report: BrowserReport, window: Int, visible: Set<Int>): Boolean {
        val pages = report.pages.filter { it.window == window }
        if (pages.any { it.inUse }) return true
        if (window in visible) return false
        return report.pages.any { it.window in visible && pages.any { p -> p.group == it.group } }
    }

    /** The processes with pages of [window] and of no other one; none if one of its pages is in use. */
    fun only(report: BrowserReport, window: Int): Set<Int> {
        val (own, others) = report.pages.partition { it.window == window }
        if (own.any { it.inUse }) return emptySet()
        return own.mapTo(HashSet()) { it.pid } - others.mapTo(HashSet()) { it.pid }
    }

    /**
     * The [Level] of each page process, from its windows' ones ([levels], by
     * key). The lightest of all it is needed for; one that isn't in the
     * result is nobody's in particular and runs like the browser itself.
     */
    fun processes(report: BrowserReport, levels: Map<Int, Level>): Map<Int, Level> {
        // Closing is up to the window; its pages stand still until then.
        fun of(page: BrowserReport.Page) = minOf(levels[page.window] ?: Level.NORMAL, Level.PAUSED)
        val groups = report.pages.groupBy { it.group }.mapValues { (_, pages) -> pages.minOf(::of) }
        val pages = report.pages.map { it to groups.getValue(it.group) }
        // One that stands still could hold a lock that a running one waits for.
        val running = pages.filter { it.second < Level.PAUSED }.mapTo(HashSet()) { it.first.origin }
        return pages
            .map { (page, level) -> page.pid to if (level == Level.PAUSED && page.origin in running) Level.SLICED else level }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.min() }
    }
}
