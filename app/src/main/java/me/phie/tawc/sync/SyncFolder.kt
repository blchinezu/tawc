package me.phie.tawc.sync

import me.phie.tawc.install.ExternalBind
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Paths of a distro's guest, as files of the host. */
object GuestPaths {
    /** A folder: where it is, and the bind it is in, if any. */
    data class Place(val dir: File, val bind: ExternalBind?)

    /** Not the distro's own files: Android's, or gone with the next start. */
    private val NOT_KEPT = setOf("dev", "proc", "sys", "run", "tmp")

    /**
     * Follows [path] in [rootfs] as the guest does, through links and
     * [binds]. The folder needn't exist. Null for a path that can't hold
     * anything lasting.
     */
    fun resolve(rootfs: File, binds: List<ExternalBind>, path: String): Place? {
        var rest = ArrayDeque(parts(path) ?: return null)
        var guest = ""
        var host = rootfs
        var bind: ExternalBind? = null
        var links = 0
        while (rest.isNotEmpty()) {
            val part = rest.removeFirst()
            val nextGuest = "$guest/$part"
            val b = binds.firstOrNull { it.guestPath.trimEnd('/') == nextGuest }
            val next = if (b != null) File(b.hostPath) else File(host, part)
            // In a bind, links are the phone's own.
            val link = if (b != null || bind != null) null
            else runCatching { Files.readSymbolicLink(next.toPath()).toString() }.getOrNull()
            if (link != null) {
                if (++links > 40) return null
                val target = if (link.startsWith("/")) link else "$guest/$link"
                rest = ArrayDeque((parts(target) ?: return null) + rest)
                guest = ""
                host = rootfs
                continue
            }
            if (guest.isEmpty() && b == null && part in NOT_KEPT) return null
            guest = nextGuest
            host = next
            if (b != null) bind = b
        }
        return Place(host, bind)
    }

    private fun parts(path: String): List<String>? {
        if (!path.startsWith("/")) return null
        val out = ArrayList<String>()
        for (p in path.split('/')) when (p) {
            "", "." -> {}
            ".." -> out.removeLastOrNull()
            else -> out += p
        }
        return out
    }
}

/**
 * What devices share, a subfolder of the folder the user picked: one file
 * per device ([DeviceFile]) and `icons/<hash>.png`.
 */
class SyncFolder(val dir: File) {
    class Contents(val files: List<DeviceFile>, /** Another device has a newer TAWC. */ val tooNew: Boolean)

    private val icons = File(dir, "icons")

    fun read(): Contents {
        var tooNew = false
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }.orEmpty().mapNotNull { f ->
            try {
                // Also a copy Syncthing made of two versions: each item in it counts for itself.
                if (f.length() > MAX_FILE) null else DeviceFile.parse(f.readText())
            } catch (_: DeviceFile.TooNew) {
                tooNew = true
                null
            } catch (_: IOException) {
                null
            }
        }
        return Contents(files, tooNew)
    }

    /** Writes [file] if it isn't there like that already; its own conflict copies go. */
    fun write(file: DeviceFile) {
        val text = file.toJson()
        val target = File(dir, "${file.device}.json")
        if (!(target.isFile && runCatching { target.readText() }.getOrNull() == text)) replace(target, text.toByteArray())
        dir.listFiles { f -> f.name.startsWith("${file.device}.sync-conflict-") }.orEmpty().forEach { it.delete() }
    }

    fun icon(hash: String): ByteArray? {
        if (!HASH.matches(hash)) return null
        val f = File(icons, "$hash.png")
        if (!f.isFile || f.length() > MAX_ICON) return null
        // Half arrived, or not what it says.
        return runCatching { f.readBytes() }.getOrNull()?.takeIf { Json.hash(it) == hash }
    }

    fun putIcon(hash: String, bytes: () -> ByteArray?) {
        val f = File(icons, "$hash.png")
        if (f.isFile && f.length() > 0) return
        val content = bytes() ?: return
        if (Json.hash(content) == hash) replace(f, content)
    }

    /** Icons no device's items name, once old enough that none is still on its way. */
    fun dropIcons(used: Set<String>, now: Long) {
        for (f in icons.listFiles().orEmpty()) {
            if (f.name.removeSuffix(".png") !in used && now - f.lastModified() > ICON_DAYS_MS) f.delete()
        }
    }

    /** Syncthing leaves files named like this alone. */
    private fun replace(target: File, bytes: ByteArray) {
        val parent = target.parentFile!!
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("can't make $parent")
        val tmp = File(parent, ".syncthing.${target.name}.tmp")
        try {
            tmp.outputStream().use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val MAX_FILE = 32L shl 20
        private const val MAX_ICON = 4L shl 20
        private const val ICON_DAYS_MS = 30L * 24 * 3600 * 1000
        private val HASH = Regex("[0-9a-f]{32}")

        /** The shares in [folder]: its subfolders that hold a device's file. */
        fun shares(folder: File): List<String> = folder.listFiles { d ->
            d.isDirectory && !d.name.startsWith(".") && d.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
                .any { f -> runCatching { DeviceFile.parse(f.readText()) != null }.getOrDefault(f.length() > 0) }
        }.orEmpty().map { it.name }.sorted()
    }
}
