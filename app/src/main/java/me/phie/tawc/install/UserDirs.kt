package me.phie.tawc.install

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Folders for file managers and file dialogs (notes/external-binds.md
 * "File managers"), refreshed on every spawn:
 *
 * - `~/.config/user-dirs.dirs` names the standard folders (Documents,
 *   Downloads, Music, Pictures, Videos) that exist in the guest home,
 *   bound or not. GLib's `g_get_user_special_dir` reads it; without it
 *   they are all unset (no session runs `xdg-user-dirs-update` here).
 * - `~/.config/gtk-3.0/bookmarks` (GTK 3 and 4) lists those folders,
 *   which GTK's and Nautilus's sidebars only show when bookmarked, then
 *   every other storage bind.
 *
 * Only what TAWC added is ever removed (`/etc/tawc/user-dirs`,
 * `/etc/tawc/bookmarks` remember it): a line the user wrote stays, and
 * one TAWC added that the user deleted (a bookmark removed in Files)
 * isn't added again.
 */
internal object UserDirs {
    /** The XDG keys TAWC fills in, with their folder in the guest home. */
    val STANDARD = listOf(
        "XDG_DOCUMENTS_DIR" to "Documents",
        "XDG_DOWNLOAD_DIR" to "Downloads",
        "XDG_MUSIC_DIR" to "Music",
        "XDG_PICTURES_DIR" to "Pictures",
        "XDG_VIDEOS_DIR" to "Videos",
    )

    /** Rootfs-relative: the user-dirs.dirs keys TAWC added. */
    const val DIRS_MARKER = "etc/tawc/user-dirs"

    /** Rootfs-relative: the bookmark URIs TAWC added. */
    const val BOOKMARKS_MARKER = "etc/tawc/bookmarks"

    private val HOME = RootfsEnv.GUEST_HOME

    /** Refresh [rootfs]'s two files for [binds]; [sharedStorage] names
     *  Android's shared storage, for its bookmark's label. Blocking. */
    @Synchronized
    fun apply(rootfs: File, binds: List<ExternalBind>, sharedStorage: String? = null) {
        val home = File(rootfs, HOME.removePrefix("/"))
        if (!realDir(home)) return
        val config = File(home, ".config")
        val gtk = File(config, "gtk-3.0")
        for (dir in listOf(config, gtk)) {
            if (Files.isSymbolicLink(dir.toPath())) return
            if (!dir.exists() && !dir.mkdir()) return
        }
        val present = STANDARD.filter { (_, name) -> exists(File(home, name)) }.map { it.second }.toSet()

        val dirsMarker = File(rootfs, DIRS_MARKER)
        val dirsFile = File(config, "user-dirs.dirs")
        val (dirsText, dirsAdded) = userDirs(read(dirsFile), readSet(dirsMarker)) { it in present }
        write(dirsFile, dirsText)
        write(dirsMarker, dirsAdded)

        val wanted = STANDARD.filter { it.second in present }.map { uri("$HOME/${it.second}") to null } +
            bindBookmarks(binds, sharedStorage)
        val marksMarker = File(rootfs, BOOKMARKS_MARKER)
        val marksFile = File(gtk, "bookmarks")
        val (marksText, marksAdded) = bookmarks(read(marksFile), readSet(marksMarker), wanted)
        write(marksFile, marksText)
        write(marksMarker, marksAdded)
    }

    /**
     * New user-dirs.dirs text (null: leave the file as it is) and the
     * keys TAWC added. A key is added as `"$HOME/<name>"` when its
     * folder exists ([present] of the name) and no line sets it, unless
     * TAWC added it before ([added]) and the user deleted it; a key TAWC
     * added is removed when its folder is gone.
     */
    internal fun userDirs(current: String?, added: Set<String>, present: (String) -> Boolean): Pair<String?, Set<String>> {
        val lines = current?.lines()?.dropLastWhile { it.isEmpty() }?.toMutableList() ?: mutableListOf()
        fun keyOf(line: String) = line.trim().substringBefore('=', "").takeIf { it.startsWith("XDG_") }
        val keys = lines.mapNotNull(::keyOf).toSet()
        val now = added.toMutableSet()
        var changed = false
        for ((key, name) in STANDARD) {
            val value = "\"\$HOME/$name\""
            if (present(name)) {
                if (key !in keys && key !in added) {
                    if (lines.isEmpty()) lines += "# Folders TAWC found in your home; edit freely."
                    lines += "$key=$value"
                    now += key
                    changed = true
                }
            } else if (key in added) {
                if (lines.removeAll { keyOf(it) == key && it.trim() == "$key=$value" }) changed = true
                now -= key
            }
        }
        return (if (changed) lines.joinToString("") { "$it\n" } else null) to now
    }

    /**
     * New bookmarks text (null: unchanged) and the URIs TAWC added, for
     * [wanted] (URI, label) in order. Lines are `<uri>[ <label>]`.
     */
    internal fun bookmarks(current: String?, added: Set<String>, wanted: List<Pair<String, String?>>): Pair<String?, Set<String>> {
        val lines = current?.lines()?.filter { it.isNotBlank() }?.toMutableList() ?: mutableListOf()
        fun uriOf(line: String) = line.substringBefore(' ')
        val want = wanted.map { it.first }.toSet()
        val now = added.filter { it in want }.toMutableSet()
        var changed = lines.removeAll { uriOf(it) in added && uriOf(it) !in want }
        val have = lines.map(::uriOf).toSet()
        for ((uri, label) in wanted) {
            if (uri in have || uri in added) continue
            lines += if (label == null) uri else "$uri $label"
            now += uri
            changed = true
        }
        return (if (changed) lines.joinToString("") { "$it\n" } else null) to now
    }

    /** Bookmarks for [binds] other than the guest home and its
     *  standard folders: Android's shared storage and root get names,
     *  the rest show their folder name. */
    internal fun bindBookmarks(binds: List<ExternalBind>, sharedStorage: String?): List<Pair<String, String?>> {
        val skip = STANDARD.map { "$HOME/${it.second}" }.toSet() + HOME
        val storage = setOfNotNull(sharedStorage?.trimEnd('/'), "/sdcard", "/storage/emulated/0")
        return binds.map { it.guestPath.trimEnd('/') to it.hostPath.trimEnd('/').ifEmpty { "/" } }
            .filter { (guest, _) -> guest.isNotEmpty() && guest !in skip }
            .distinctBy { it.first }
            .map { (guest, host) ->
                uri(guest) to when (host) {
                    in storage -> "Android storage"
                    "/" -> "Android"
                    else -> null
                }
            }
    }

    internal fun uri(path: String): String = URI("file", "", path, null).toASCIIString()

    private fun realDir(f: File) = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** A folder, or a link the user made to one (its target is a guest path). */
    private fun exists(f: File) = realDir(f) || Files.isSymbolicLink(f.toPath())

    private fun read(f: File): String? = f.takeIf { it.isFile }?.readText()

    private fun readSet(f: File): Set<String> = read(f)?.lines()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    private fun write(f: File, text: String?) {
        if (text == null) return
        val tmp = File(f.parentFile, ".${f.name}.tawc-new")
        tmp.writeText(text)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun write(marker: File, keys: Set<String>) {
        val text = keys.sorted().joinToString("") { "$it\n" }
        if (read(marker) == text || (keys.isEmpty() && !marker.exists())) return
        marker.parentFile?.mkdirs()
        marker.writeText(text)
    }
}
