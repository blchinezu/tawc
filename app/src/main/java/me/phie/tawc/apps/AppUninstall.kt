package me.phie.tawc.apps

import java.io.File
import java.nio.file.Files

/**
 * Uninstall from a home-screen tile's long-press menu
 * (notes/app-installer.md): what removing a tile's `.desktop` file
 * means, either the package that owns it (read from the rootfs's
 * package database) or the catalog app whose `remove.sh` made it, and
 * the terminal command running `uninstall.sh`.
 */
object AppUninstall {
    sealed class Target {
        data class Package(val name: String) : Target()
        data class App(val id: String) : Target()
    }

    /**
     * What uninstalling the launcher file at guest path [desktop]
     * removes, or null when TAWC can't remove it: no package owns it
     * and no catalog app made it, or it's a [protected] package.
     * Blocking (the first call per database state reads it whole).
     */
    fun targetFor(
        rootfs: File,
        family: String,
        desktop: String,
        catalog: List<CatalogApp>,
        protected: Collection<String>,
    ): Target? {
        catalog.firstOrNull { it.removable && desktop in it.desktop }?.let { return Target.App(it.id) }
        val pkg = desktopOwners(rootfs, family)[desktop] ?: return null
        return if (pkg in protected) null else Target.Package(pkg)
    }

    /**
     * The guest path of [hostPath], a file under [rootfs], or null.
     * The launcher scan reports paths under the canonical rootfs
     * (`/data/data/<pkg>/...`) while the app's own paths start at
     * `/data/user/0/<pkg>/...`, a symlink to it, so both count.
     */
    fun guestPath(rootfs: File, hostPath: String): String? {
        val roots = listOfNotNull(rootfs.path, runCatching { rootfs.canonicalPath }.getOrNull())
        for (r in roots) {
            val prefix = r.trimEnd('/') + "/"
            if (hostPath.startsWith(prefix)) return "/" + hostPath.removePrefix(prefix)
        }
        return null
    }

    /** The terminal command: uninstall.sh with [protected] as the packages it must not take along. */
    fun command(family: String, target: Target, protected: List<String>): String {
        require(family == "debian" || family == "arch") { "bad family" }
        val args = when (target) {
            is Target.Package -> listOf("package", target.name) + protected
            is Target.App -> listOf("app", target.id)
        }
        require(args.all { it.matches(NAME) }) { "bad name" }
        return "bash ${AppCatalog.GUEST_DIR}/uninstall.sh $family ${args.joinToString(" ")}"
    }

    /** Package names of both families, which are also safe unquoted. */
    private val NAME = Regex("[A-Za-z0-9@_+][A-Za-z0-9@._+-]*")

    private class Index(val stamp: Long, val owners: Map<String, String>)

    private val cache = HashMap<String, Index>()

    /**
     * Guest path of every packaged `.desktop` file under an
     * `applications` directory, to its package. Cached until the
     * database changes (dpkg rewrites its status file on every run;
     * pacman adds and removes a directory per package version).
     */
    @Synchronized
    fun desktopOwners(rootfs: File, family: String): Map<String, String> {
        val stampFile = when (family) {
            "debian" -> File(rootfs, "var/lib/dpkg/status")
            "arch" -> File(rootfs, "var/lib/pacman/local")
            else -> return emptyMap()
        }
        val stamp = readable(stampFile).lastModified()
        val key = "$family:${rootfs.path}"
        cache[key]?.takeIf { it.stamp == stamp && stamp != 0L }?.let { return it.owners }
        val owners = if (family == "debian") {
            dpkgOwners(File(rootfs, "var/lib/dpkg/info"))
        } else {
            pacmanOwners(stampFile)
        }
        cache[key] = Index(stamp, owners)
        return owners
    }

    private const val LINK_TOKEN = "tawcroot:link:"

    /**
     * [f], or the link-store object it names when tawcroot made it a
     * hardlink (notes/tawcroot/link-emulation.md): such a name is a
     * host symlink to the literal `tawcroot:link:<token>`, dangling
     * for Android, and the data is in `<rootfs>/../tawcroot/link/<token>`.
     */
    fun readable(f: File): File {
        val target = runCatching { Files.readSymbolicLink(f.toPath()).toString() }.getOrNull() ?: return f
        if (!target.startsWith(LINK_TOKEN)) return f
        val token = target.removePrefix(LINK_TOKEN)
        if (token.isEmpty() || token.contains('/')) return f
        // The rootfs is the ancestor whose sibling is the store.
        var dir = f.parentFile
        while (dir != null) {
            val store = File(dir.parentFile ?: return f, "tawcroot/link/$token")
            if (dir.name == "rootfs" && store.exists()) return store
            dir = dir.parentFile
        }
        return f
    }

    private fun isDesktop(path: String) = path.endsWith(".desktop") && path.contains("/applications/")

    /** `info/<pkg>[:<arch>].list`: one absolute path per line. */
    fun dpkgOwners(info: File): Map<String, String> {
        val out = HashMap<String, String>()
        for (f in info.listFiles().orEmpty()) {
            if (!f.name.endsWith(".list")) continue
            val pkg = f.name.removeSuffix(".list").substringBefore(':')
            runCatching {
                readable(f).useLines { lines -> lines.filter(::isDesktop).forEach { out[it] = pkg } }
            }
        }
        return out
    }

    /** `local/<name>-<ver>-<rel>/`: `desc` has `%NAME%`, `files` relative paths. */
    fun pacmanOwners(local: File): Map<String, String> {
        val out = HashMap<String, String>()
        for (dir in local.listFiles().orEmpty()) {
            val files = readable(File(dir, "files"))
            if (!files.isFile) continue
            runCatching {
                val desktops = files.useLines { lines -> lines.map { "/$it" }.filter(::isDesktop).toList() }
                if (desktops.isEmpty()) return@runCatching
                val pkg = readable(File(dir, "desc")).useLines { lines ->
                    lines.dropWhile { it != "%NAME%" }.drop(1).firstOrNull()
                } ?: return@runCatching
                for (d in desktops) out[d] = pkg
            }
        }
        return out
    }
}
