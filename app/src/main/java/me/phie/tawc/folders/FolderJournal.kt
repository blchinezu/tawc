package me.phie.tawc.folders

import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A file there as of some time. */
internal data class Version(val size: Long, val mtime: Long) {
    companion object {
        /** What is there is half of an upload from here: nobody else's. */
        val HALF = Version(-2, 0)
        /** Nobody knows what it was: no file there is the same. */
        val UNKNOWN = Version(-1, 0)
    }
}

/** A local copy as of some time. */
internal data class Local(val size: Long, val sec: Long, val nsec: Long)

/** How far the changes of a file got. */
internal enum class Saved {
    /** A program may have been in the middle of writing it. */
    OPEN,
    /** The program was done with it. */
    CLOSED,
    /** And the disk has all of it, whatever happens to the power. */
    SAFE,
}

/**
 * The files opened for writing that may not be on the other machine yet, on
 * the disk: should Android end TAWC, the next mount goes on with them. Lines
 * are only added, so keeping it costs one small write per change. Paths are
 * in the folder, as Latin-1 text.
 */
internal class FolderJournal(private val file: File) {
    /**
     * [base]: what the changes were made on, null for a new file. [synced]:
     * the local copy when both were last the same. [mode]: what the upload
     * is to set. [from]: it is being put there from this file in `kept/`.
     * [was]: its path before it was renamed, which may not have happened.
     * [left]: what it is still called there, and what that is.
     */
    data class Entry(
        val base: Version?, val synced: Local?, val mode: Int?, val from: String? = null, val was: String? = null,
        val saved: Saved = Saved.CLOSED, val left: Map<String, Version?> = emptyMap(),
    )

    private var entries = LinkedHashMap<String, Entry>()
    private var out: FileOutputStream? = null
    private var written = 0L
    /** A line didn't get onto the disk: the next one starts the file over. */
    private var torn = false

    @Synchronized
    fun put(path: String, entry: Entry) {
        if (entries.put(path, entry) != entry || torn) add(line(path, entry))
    }

    @Synchronized
    fun remove(path: String) {
        if (entries.remove(path) == null) return
        if (entries.isEmpty() && written > START_OVER) clear() else add(JSONArray().put("-").put(path))
    }

    /**
     * [rename] calls [from] now [to]: a file, or a folder with files in it.
     * Its result, below 0 if it failed. IOException: it wasn't even tried.
     */
    @Synchronized
    fun moving(from: String, to: String, rename: () -> Int): Int {
        val before = entries
        entries = moved(before, from, to) ?: return rename()
        try {
            add(JSONArray().put("m").put(from).put(to))
        } catch (e: IOException) {
            entries = before
            throw e
        }
        val r = rename()
        if (r < 0) entries = before else entries.replaceAll { _, e -> e.copy(was = null) }
        // Should it not get onto the disk, the next line starts the file over.
        runCatching { if (r < 0) startOver() else add(JSONArray().put("done")) }.onFailure { torn = true }
        return r
    }

    /** A file waits for longer: then it should outlive more than TAWC. */
    @Synchronized
    fun sync() {
        runCatching { out?.fd?.sync() }
    }

    @Synchronized
    fun clear() {
        entries = LinkedHashMap()
        runCatching { out?.close() }
        out = null
        torn = false
        file.delete()
    }

    private fun add(line: JSONArray) {
        try {
            if (torn) return startOver()
            val o = out ?: FileOutputStream(file, false).also {
                out = it
                written = 0
                it.write(bytes(JSONArray().put("b").put(BOOT)))
            }
            val b = bytes(line)
            o.write(b)
            written += b.size
        } catch (e: IOException) {
            torn = true
            throw e
        }
    }

    private fun startOver() {
        runCatching { out?.close() }
        out = null
        val next = File(file.path + ".new")
        FileOutputStream(next).use { o ->
            o.write(bytes(JSONArray().put("b").put(BOOT)))
            for ((path, e) in entries) o.write(bytes(line(path, e)))
        }
        if (!next.renameTo(file)) throw IOException("journal")
        out = FileOutputStream(file, true)
        written = file.length()
        torn = false
    }

    companion object {
        private const val START_OVER = 64 * 1024

        /** Another one after each start of the device. */
        private val BOOT: String by lazy { runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrDefault("") }

        private fun bytes(line: JSONArray) = (line.toString() + "\n").toByteArray()

        private fun line(path: String, e: Entry) = JSONArray().put("+").put(path)
            .put(e.base?.let { JSONArray().put(it.size).put(it.mtime) })
            .put(e.synced?.let { JSONArray().put(it.size).put(it.sec).put(it.nsec) })
            .put(e.mode).put(e.from).put(e.saved.ordinal).put(left(e.left))

        fun left(names: Map<String, Version?>): JSONArray? = if (names.isEmpty()) null else JSONArray().apply {
            for ((path, v) in names) put(JSONArray().put(path).apply { v?.let { put(it.size).put(it.mtime) } })
        }

        fun left(a: JSONArray?): Map<String, Version?> = if (a == null) emptyMap() else (0 until a.length()).associate { i ->
            val n = a.getJSONArray(i)
            n.getString(0) to if (n.length() > 2) Version(n.getLong(1), n.getLong(2)) else null
        }

        private fun moved(entries: LinkedHashMap<String, Entry>, from: String, to: String): LinkedHashMap<String, Entry>? {
            val inside = entries.keys.filter { it == from || it.startsWith("$from/") }
            if (inside.isEmpty()) return null
            val next = LinkedHashMap(entries)
            val moved = inside.associate { to + it.removePrefix(from) to next.remove(it)!!.copy(was = it) }
            return next.apply { putAll(moved) }
        }

        /** What [file] says, as far as it was written. Throws if it can't be read. */
        fun read(file: File): Map<String, Entry> = parse(file).first

        /** [read], but what the device may have lost when it went off is said to be [Saved.OPEN]. */
        fun readSure(file: File): Map<String, Entry> {
            val (entries, boot) = parse(file)
            if (boot == null || boot == BOOT) return entries
            return entries.mapValues { (_, e) -> if (e.saved == Saved.CLOSED) e.copy(saved = Saved.OPEN) else e }
        }

        private fun parse(file: File): Pair<Map<String, Entry>, String?> {
            var entries = LinkedHashMap<String, Entry>()
            var boot: String? = null
            if (!file.exists()) return entries to null
            for (text in file.readLines()) {
                val a = runCatching { JSONArray(text) }.getOrNull() ?: continue
                val path = a.optString(1)
                when (a.optString(0)) {
                    "b" -> boot = path
                    "+" -> entries[path] = Entry(
                        a.optJSONArray(2)?.let { Version(it.getLong(0), it.getLong(1)) },
                        a.optJSONArray(3)?.let { Local(it.getLong(0), it.getLong(1), it.getLong(2)) },
                        if (a.isNull(4)) null else a.optInt(4),
                        if (a.isNull(5)) null else a.optString(5),
                        saved = Saved.entries[a.optInt(6, 1)], left = left(a.optJSONArray(7)),
                    )
                    "-" -> entries.remove(path)
                    "m" -> moved(entries, path, a.optString(2))?.let { entries = it }
                    "done" -> entries.replaceAll { _, e -> e.copy(was = null) }
                }
            }
            return entries to boot
        }
    }
}

/**
 * Files an earlier mount couldn't upload any more, put aside in `kept/`
 * before the local copies go: `kept.json` has path, [FolderJournal.Entry]
 * and the file's name there. A file is never in neither of the two, at
 * whatever step TAWC is ended.
 */
internal class FolderKept(private val base: File, private val disk: FolderDisk) {
    class Item(val path: String, val entry: FolderJournal.Entry, val file: String)

    private val dir = File(base, "kept")
    private val index = File(base, "kept.json")
    private val journal = File(base, JOURNAL)

    /** Call before the local copies are deleted. Also what was kept earlier. Throws if that fails; then they have to stay. */
    fun collect(tree: String): List<Item> {
        val before = read()
        val dirty = changed(tree)
        if (dirty.isEmpty()) return before
        dir.mkdirs()
        var n = before.maxOfOrNull { it.file.toIntOrNull() ?: 0 } ?: 0
        val now = dirty.map { (path, at, e) -> at to Item(path, e, "${++n}") }
        // First the list: a file that isn't there yet is still in the journal.
        write(before + now.map { it.second })
        for ((at, i) in now) {
            if (disk.rename("$tree/$at", pathOf(i)) != 0) throw IOException("can't keep ${i.path}")
            disk.sync(pathOf(i))
        }
        return before + now.map { it.second }
    }

    /** By path and where it is in the [tree]. */
    private fun changed(tree: String): List<Triple<String, String, FolderJournal.Entry>> = FolderJournal.readSure(journal).mapNotNull { (path, e) ->
        // Never got out of `kept/`.
        if (e.from != null && File(dir, e.from).isFile) return@mapNotNull null
        // Still there by its old name: then it wasn't renamed any more.
        val at = listOfNotNull(e.was, path).firstOrNull { disk.lstat("$tree/$it") != null } ?: return@mapNotNull null
        if (!isDirty("$tree/$at", e)) return@mapNotNull null
        // Maybe half of it: that doesn't replace anything, it goes beside it.
        val half = e.saved == Saved.OPEN && e.base != null && e.base != Version.HALF
        Triple(path, at, if (half) e.copy(base = Version.UNKNOWN) else e)
    }

    private fun isDirty(path: String, e: FolderJournal.Entry): Boolean {
        val s = disk.lstat(path) ?: return false
        return s.mode and Attr.FMT == Attr.FILE && !s.hollow && Local(s.size, s.sec, s.nsec) != e.synced
    }

    fun pathOf(item: Item): String = "$dir/${item.file}"

    fun read(): List<Item> {
        if (!index.exists()) return emptyList()
        val a = try {
            JSONArray(index.readText())
        } catch (e: org.json.JSONException) {
            throw IOException("kept.json: ${e.message}")
        }
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val file = o.optString("file")
            if (!File(dir, file).isFile) return@mapNotNull null
            val base = o.optJSONArray("base")?.let { Version(it.getLong(0), it.getLong(1)) }
            val mode = if (o.has("mode")) o.getInt("mode") else null
            Item(o.optString("path"), FolderJournal.Entry(base, null, mode, saved = Saved.SAFE, left = FolderJournal.left(o.optJSONArray("left"))), file)
        }
    }

    private fun write(items: List<Item>) {
        val a = JSONArray()
        for (i in items) a.put(
            org.json.JSONObject().put("path", i.path).put("file", i.file).apply {
                i.entry.base?.let { put("base", JSONArray().put(it.size).put(it.mtime)) }
                i.entry.mode?.let { put("mode", it) }
                put("left", FolderJournal.left(i.entry.left))
            },
        )
        atomicWriteText(index, a.toString())
    }

    /** Hands each file to [to], with its path, for good where that is true. */
    fun handOver(tree: String, to: (path: String, file: String) -> Boolean) = keep(collect(tree).filterNot { to(it.path, pathOf(it)) })

    /** Only [items] still wait. */
    fun keep(items: List<Item>) {
        if (items.isNotEmpty()) return write(items)
        index.delete()
        disk.remove(dir.path, itself = true)
    }

    /** How many files wait for the next mount. */
    fun count(tree: String): Int = read().size + changed(tree).size

    companion object {
        const val JOURNAL = "journal"
    }
}
