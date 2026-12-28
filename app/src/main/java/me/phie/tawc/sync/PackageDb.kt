package me.phie.tawc.sync

import me.phie.tawc.apps.AppUninstall
import java.io.File

/** The packages of a rootfs, from its package manager's database. */
class PackageDb private constructor(
    /** Name to whether it was asked for (not only another package's dependency). */
    private val packages: Map<String, Boolean>,
    /** Nothing half installed. */
    val clean: Boolean,
) {
    fun has(name: String): Boolean = name in packages
    fun askedFor(name: String): Boolean = packages[name] == true

    companion object {
        /** Null when there is no such database. Reads all of it: a few hundred KB. */
        fun read(rootfs: File, family: String): PackageDb? = when (family) {
            "debian" -> runCatching {
                val auto = File(rootfs, "var/lib/apt/extended_states").let { f ->
                    if (AppUninstall.readable(f).isFile) autoInstalled(AppUninstall.readable(f).readText()) else emptySet()
                }
                val (all, clean) = dpkg(AppUninstall.readable(File(rootfs, "var/lib/dpkg/status")).readText())
                PackageDb(
                    all.associateWith { it !in auto },
                    clean && File(rootfs, "var/lib/dpkg/updates").list().isNullOrEmpty(),
                )
            }.getOrNull()
            "arch" -> File(rootfs, "var/lib/pacman/local").listFiles()?.let { dirs ->
                val names = dirs.mapNotNull { d ->
                    if (d.name == "ALPM_DB_VERSION") return@mapNotNull null
                    val desc = AppUninstall.readable(File(d, "desc"))
                    runCatching { pacmanDesc(desc.readText()) }.getOrNull()
                }.toMap()
                PackageDb(names, !File(rootfs, "var/lib/pacman/db.lck").exists())
            }?.takeIf { it.packages.isNotEmpty() }
            else -> null
        }

        /** Installed packages in dpkg's status file, and whether none is half done. */
        fun dpkg(status: String): Pair<Set<String>, Boolean> {
            val out = HashSet<String>()
            var clean = true
            var name = ""
            for (line in status.lineSequence()) {
                if (line.startsWith("Package: ")) name = line.substring(9).trim()
                else if (line.startsWith("Status: ")) when (line.substringAfterLast(' ')) {
                    "installed" -> out += name
                    "config-files", "not-installed" -> {}
                    else -> clean = false
                }
            }
            return out to clean
        }

        /** Packages apt's extended_states marks as automatic. */
        fun autoInstalled(states: String): Set<String> {
            val out = HashSet<String>()
            var name = ""
            for (line in states.lineSequence()) {
                if (line.startsWith("Package: ")) name = line.substring(9).trim()
                else if (line.trim() == "Auto-Installed: 1") out += name
            }
            return out
        }

        /** Name and explicitness in a package's `desc`. */
        fun pacmanDesc(desc: String): Pair<String, Boolean>? {
            val lines = desc.lines()
            fun field(key: String) = lines.indexOf("%$key%").takeIf { it >= 0 }?.let { lines.getOrNull(it + 1) }
            return (field("NAME") ?: return null) to (field("REASON") != "1")
        }
    }
}
