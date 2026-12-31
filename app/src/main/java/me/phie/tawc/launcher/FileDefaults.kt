package me.phie.tawc.launcher

import me.phie.tawc.apk.ApkOpenerFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Which app opens a file from Files (notes/launcher.md "Default apps for
 * files"). A desktop ships such a list; a bare distro has none, and then
 * the app last picked under "Open With" wins, else the first by name:
 * Firefox before Image Viewer. This writes the system-wide list from the
 * installed apps. What the user sets as default wins over it. Android's
 * apps go to TAWC ([ApkOpenerFiles]).
 */
internal object FileDefaults {
    /** In the rootfs. */
    const val FILE = "etc/xdg/mimeapps.list"

    const val MARKER = "# Written by TAWC from the installed apps. Delete this line to keep your own changes."

    /** Made to open files of that kind, rather than to edit them. */
    private val MADE_FOR_IT = setOf("Viewer", "Player")
    private const val BROWSER = "WebBrowser"
    private const val FOLDER = "inode/directory"

    /** The browser's own; its settings decide. */
    private val WEB = setOf("text/html", "application/xhtml+xml", "application/xhtml_xml")

    /** 0 for an app made to open [type], 2 for a browser, 1 for others. */
    private fun rank(type: String, entry: LauncherEntry): Int = when {
        BROWSER in entry.categories -> 2
        type == FOLDER && "FileManager" in entry.categories -> 0
        entry.categories.any { it in MADE_FOR_IT } -> 0
        else -> 1
    }

    /**
     * File type to desktop id. Only where there is something to say: an
     * app made for the type, or one that isn't a browser while a browser
     * wants it too.
     */
    fun defaults(entries: List<LauncherEntry>): Map<String, String> {
        val claims = sortedMapOf<String, MutableList<LauncherEntry>>()
        for (entry in entries) {
            if (entry.source != LauncherEntry.Source.DESKTOP) continue
            for (type in entry.mimeTypes) {
                if (type in WEB || type.startsWith("x-scheme-handler/")) continue
                claims.getOrPut(type) { mutableListOf() }.add(entry)
            }
        }
        val chosen = LinkedHashMap<String, String>()
        for ((type, apps) in claims) {
            val best = apps.minWith(compareBy({ rank(type, it) }, { it.id }))
            val rank = rank(type, best)
            if (rank == 0 || (rank == 1 && apps.any { BROWSER in it.categories })) chosen[type] = best.id
        }
        return chosen
    }

    fun content(defaults: Map<String, String>): String =
        defaults.entries.joinToString("\n", "$MARKER\n[Default Applications]\n", "\n") { (type, id) -> "$type=$id.desktop" }

    /**
     * Bring [rootfs]'s list up to date with [entries], a scan of it. A
     * list that isn't ours stays. Returns whether anything changed.
     * Blocking.
     */
    @Synchronized
    fun apply(rootfs: File, entries: List<LauncherEntry>): Boolean {
        if (entries.isEmpty()) return false // a failed scan
        val etc = File(rootfs, "etc").toPath()
        val list = File(rootfs, FILE).toPath()
        val dir = list.parent
        if (!Files.isDirectory(etc, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
        val old = if (Files.exists(list, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(list, LinkOption.NOFOLLOW_LINKS)) return false
            list.toFile().readText().also { if (!it.startsWith(MARKER)) return false }
        } else {
            null
        }
        val defaults = defaults(entries) + ApkOpenerFiles.defaults(rootfs)
        if (defaults.isEmpty()) return old != null && Files.deleteIfExists(list)
        val new = content(defaults)
        if (new == old) return false
        if (!Files.exists(dir)) {
            Files.createDirectory(dir)
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val tmp = dir.resolve(".mimeapps.list.tawc-new")
        tmp.toFile().writeText(new)
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"))
        Files.move(tmp, list, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return true
    }
}
