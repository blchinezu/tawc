package me.phie.tawc.sync

import me.phie.tawc.install.ExternalBind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.TreeSet

/** Paths of a distro's guest, as files of the host. */
object GuestPaths {
    /** A folder: where it is, and the bind it is in, if any. */
    data class Place(val dir: File, val bind: ExternalBind?)

    /** Not the distro's own files: Android's, or gone with the next start. */
    private val NOT_KEPT = setOf("dev", "proc", "sys", "run", "tmp")

    /**
     * Follows [path] in [rootfs] as the guest does, through links and
     * [binds]. The folder needn't exist. Null for a path that can't hold
     * anything lasting, unless that doesn't matter ([lasting]).
     */
    fun resolve(rootfs: File, binds: List<ExternalBind>, path: String, lasting: Boolean = true): Place? {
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
            if (lasting && guest.isEmpty() && b == null && part in NOT_KEPT) return null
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
 * per device ([DeviceFile]) and the icons, all encrypted ([ShareBox]).
 * Anything else in it is left alone and never believed.
 */
class SyncFolder(
    val dir: File,
    /** The one whose folder this is ([SyncConfig.device]). */
    private val device: String,
    private val passphrase: Passphrase,
    private val rounds: Int = ShareBox.ROUNDS,
) {
    class Contents(
        val files: List<DeviceFile>,
        /** Another device has a newer TAWC. */
        val tooNew: Boolean,
        /** What the files of other devices have in front that were encrypted with another passphrase. */
        val shut: Set<String>,
    )

    private val icons = File(dir, "icons")
    private val share = dir.name.lowercase(Locale.ROOT)

    /** For the files that the passphrase opens; the first is the one to write with. */
    private var found: List<ShareBox> = emptyList()
    private val boxes: List<ShareBox> get() = found.ifEmpty { listOf(ShareBox.of(passphrase.text, passphrase.salt(rounds))) }

    fun read(): Contents {
        var tooNew = false
        val shut = HashSet<String>()
        val salts = TreeSet<ShareBox.Salt>()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".$EXT") && !f.name.startsWith(".") }.orEmpty().mapNotNull { f ->
            try {
                if (f.length() > MAX_FILE) return@mapNotNull null
                val bytes = f.readBytes()
                val header = ShareBox.header(bytes) ?: return@mapNotNull null
                val box = ShareBox.of(passphrase.text, header.salt)
                // Also a copy Syncthing made of two versions: each item in it counts for itself.
                val from = f.name.substringBefore('.')
                if (!box.fits(header)) {
                    if (from != device) shut += header.salt.hex
                    return@mapNotNull null
                }
                val text = box.open(nameOf(from), bytes)?.decodeToString() ?: return@mapNotNull null
                salts += header.salt
                DeviceFile.parse(text)?.takeIf { it.device == from }
            } catch (_: ShareBox.TooNew) {
                tooNew = true
                null
            } catch (_: DeviceFile.TooNew) {
                tooNew = true
                null
            } catch (_: IOException) {
                null
            }
        }
        found = salts.map { ShareBox.of(passphrase.text, it) }
        return Contents(files, tooNew, shut)
    }

    /** Writes [file] if it isn't there like that already; its own conflict copies go. */
    fun write(file: DeviceFile) {
        val text = file.toJson()
        val target = File(dir, "$device.$EXT")
        val box = boxes.first()
        val same = target.isFile && runCatching { box.open(nameOf(device), target.readBytes())?.decodeToString() }.getOrNull() == text
        if (!same) replace(target, box.close(nameOf(device), text.toByteArray()))
        dir.listFiles { f -> f.name.startsWith("$device.sync-conflict-") }.orEmpty().forEach { it.delete() }
    }

    /** A file is only good for its device and share. */
    private fun nameOf(device: String) = "$share/$device"

    private fun iconFile(box: ShareBox, hash: String) = File(icons, "${box.iconName(hash)}.$EXT")

    fun icon(hash: String): ByteArray? {
        if (!HASH.matches(hash)) return null
        return boxes.firstNotNullOfOrNull { box ->
            val f = iconFile(box, hash)
            if (!f.isFile || f.length() > MAX_ICON) return@firstNotNullOfOrNull null
            // Half arrived, or not what it says.
            runCatching { box.openIcon(hash, f.readBytes()) }.getOrNull()?.takeIf { Json.hash(it) == hash }
        }
    }

    fun putIcon(hash: String, bytes: () -> ByteArray?) {
        val box = boxes.first()
        val f = iconFile(box, hash)
        if (f.isFile && f.length() > 0) return
        val content = bytes() ?: return
        if (Json.hash(content) == hash) replace(f, box.closeIcon(hash, content))
    }

    /** Icons no device's items name, once old enough that none is still on its way. */
    fun dropIcons(used: Set<String>, now: Long) {
        val names = boxes.flatMap { box -> used.map { iconFile(box, it).name } }.toSet()
        for (f in icons.listFiles { f -> f.name.endsWith(".$EXT") }.orEmpty()) {
            if (f.name !in names && now - f.lastModified() > ICON_DAYS_MS) f.delete()
        }
    }

    /**
     * Deletes what TAWC wrote before 1.75 for everybody to read, also other
     * devices': each file once [items] has all that is in it. Nothing is
     * taken from there, and one with something newer stays for its device
     * to delete.
     */
    fun dropPlain(items: Map<String, SyncItem>) {
        var left = false
        for (f in dir.listFiles { f -> f.isFile && PLAIN.matches(f.name) }.orEmpty()) {
            val file = runCatching { DeviceFile.parse(f.readText()) }.getOrNull()
            if (file == null || file.items.any { (key, item) -> item.newerThan(items[key]) } || !f.delete()) left = true
        }
        if (!left) icons.listFiles { f -> f.isFile && PLAIN_ICON.matches(f.name) }.orEmpty().forEach { it.delete() }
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
        const val EXT = "tawc"
        private const val MAX_FILE = 32L shl 20
        private const val MAX_ICON = 4L shl 20
        private const val ICON_DAYS_MS = 30L * 24 * 3600 * 1000
        private val HASH = Regex("[0-9a-f]{32}")
        private val PLAIN = Regex("""[a-z0-9]{6,32}(\.sync-conflict-[^/]*)?\.json""")
        private val PLAIN_ICON = Regex("""[0-9a-f]{32}(\.sync-conflict-[^/]*)?\.png""")

        /** The shares in [folder]: its subfolders that hold a device's file, also one from before 1.75. */
        fun shares(folder: File): List<String> = folder.listFiles { d ->
            d.isDirectory && !d.name.startsWith(".") && d.listFiles().orEmpty().any { f -> !f.name.startsWith(".") && isDevices(f) }
        }.orEmpty().map { it.name }.sorted()

        private fun isDevices(f: File): Boolean = when {
            f.name.endsWith(".$EXT") -> try {
                f.inputStream().use { ShareBox.header(it.readNBytesCompat(1024)) } != null
            } catch (_: ShareBox.TooNew) {
                true
            } catch (_: IOException) {
                false
            }
            PLAIN.matches(f.name) -> runCatching { DeviceFile.parse(f.readText()) != null }.getOrDefault(false)
            else -> false
        }

        /** `readNBytes` is Android 13's. */
        private fun InputStream.readNBytesCompat(count: Int): ByteArray {
            val buffer = ByteArray(count)
            var n = 0
            while (n < count) n += read(buffer, n, count - n).takeIf { it > 0 } ?: break
            return buffer.copyOf(n)
        }
    }
}
