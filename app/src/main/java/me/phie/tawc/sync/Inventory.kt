package me.phie.tawc.sync

import me.phie.tawc.apps.AppUninstall
import me.phie.tawc.apps.CatalogApp
import org.json.JSONObject
import java.io.File
import java.util.zip.GZIPInputStream

/** Which apps, packages and repositories of a distro sync is about, as they are now. */
class Inventory private constructor(
    /** Item key to data. */
    val here: Map<String, String>,
    /** For [SyncState.logs]. */
    val logs: Map<String, String>,
    private val removed: Set<String>,
    private val anyRemoval: Boolean,
    private val uninstalled: Set<String>,
    private val reposReadable: Boolean,
) {
    /** Whether the user removed [key], which was here before: only then it goes elsewhere too. */
    fun asked(key: String): Boolean = when {
        key.startsWith(SyncKey.PACKAGE) -> SyncKey.nameOf(key) in removed
        // Its package may have any name; the scripts note an app from outside the package manager.
        key.startsWith(SyncKey.APP) -> anyRemoval || SyncKey.nameOf(key) in uninstalled
        else -> reposReadable
    }

    /** The same later on: nothing was removed since. */
    fun settled() = Inventory(here, logs, emptySet(), false, emptySet(), reposReadable)

    /** What stays the same for a distro. */
    class Source(
        val rootfs: File,
        /** `Distro.key` and `Distro.appFamily`. */
        val distro: String,
        val family: String,
        val basePackages: List<String>,
        val catalog: List<CatalogApp>,
        /** The text of every install script of Install apps. */
        val scripts: List<String>,
    ) {
        val repos = Repos(rootfs, family, Repos.namesIn(scripts))
        val scriptWords: Set<String> by lazy { scripts.flatMap { it.split(WORD) }.toHashSet() }
        val log: String = if (family == "arch") "var/log/pacman.log" else "var/log/apt/history.log"
    }

    companion object {
        /** Written by uninstall.sh. */
        const val APPS_LOG = "var/log/tawc-apps.log"
        private const val DATA = "{}"
        private val WORD = Regex("[^A-Za-z0-9@._+-]+")

        /**
         * Null while the package database can't be read or something in it is
         * half done. [known]: keys that are synced already, here or elsewhere.
         */
        fun read(source: Source, known: Set<String>, logs: Map<String, String>, pacmanKeys: String?): Inventory? {
            val db = PackageDb.read(source.rootfs, source.family)?.takeIf { it.clean } ?: return null
            val here = LinkedHashMap<String, String>()

            val apps = source.catalog.filter { app ->
                val main = app.mainPackage(source.family)
                app.supports(source.family, source.distro) && app.isInstalledIn(source.rootfs, source.family) &&
                    (main == null || db.has(main))
            }
            for (app in apps) here[SyncKey.APP + app.id] = DATA

            val positions = HashMap(logs)
            val log = PackageLog.read(AppUninstall.readable(File(source.rootfs, source.log)), logs[source.log])
            val events = when {
                log == null -> emptyList()
                source.family == "arch" -> PackageLog.pacman(log.text, source.basePackages)
                log.whole -> PackageLog.apt(rotated(source) + log.text)
                else -> PackageLog.apt(log.text)
            }
            positions[source.log] = log?.position ?: PackageLog.START
            val covered = apps.mapNotNull { it.mainPackage(source.family) }.toSet()
            val names = known.filter { it.startsWith("${SyncKey.PACKAGE}${source.distro}:") }.map(SyncKey::nameOf).toMutableSet()
            events.filterNot { it.isTawcs(source.basePackages, source.scriptWords) }.flatMap { it.installed }
                .filterTo(names) { it !in source.basePackages && it !in covered }
            for (n in names) if (PACKAGE_NAME.matches(n) && db.askedFor(n)) here[SyncKey.pkg(source.distro, n)] = DATA

            for ((name, data) in source.repos.read(pacmanKeys)) here[SyncKey.repo(source.distro, name)] = data

            val appsLog = PackageLog.read(File(source.rootfs, APPS_LOG), logs[APPS_LOG])
            positions[APPS_LOG] = appsLog?.position ?: PackageLog.START
            // A log read whole says nothing about when.
            val removals = events.filter { it.removes && log?.whole == false }
            return Inventory(
                here = here,
                logs = positions,
                removed = removals.flatMap { it.removed }.toSet(),
                anyRemoval = removals.any { it.removed.isNotEmpty() },
                uninstalled = if (appsLog?.whole != false) emptySet()
                else appsLog.text.lines().mapNotNull { UNINSTALLED.matchEntire(it)?.groupValues?.get(1) }.toSet(),
                reposReadable = source.repos.readable,
            )
        }

        private fun rotated(source: Source): String {
            val log = File(source.rootfs, source.log)
            return log.parentFile?.listFiles { f -> f.name.startsWith(log.name + ".") }.orEmpty()
                .sortedByDescending { it.lastModified() }.reversed().joinToString("") { f ->
                    runCatching {
                        val stream = if (f.name.endsWith(".gz")) GZIPInputStream(f.inputStream()) else f.inputStream()
                        stream.use { it.readBytes().decodeToString() } + "\n\n"
                    }.getOrDefault("")
                }
        }

        private val UNINSTALLED = Regex("""\d+ uninstalled ([a-z0-9-]+)""")

        /** Of both families, and safe in a command. */
        val PACKAGE_NAME = Regex("[A-Za-z0-9@_][A-Za-z0-9@._+-]*")

        /** Guest paths of what [pkg] installed; with [parts] also of the packages named after it (`vlc-bin`). */
        fun filesOf(rootfs: File, family: String, pkg: String, parts: Boolean = false): Set<String> = runCatching {
            fun ours(name: String) = name == pkg || parts && name.startsWith("$pkg-")
            if (family == "debian") {
                File(rootfs, "var/lib/dpkg/info").listFiles { f -> f.name.endsWith(".list") && ours(f.name.removeSuffix(".list").substringBefore(':')) }
                    .orEmpty().flatMap { AppUninstall.readable(it).readLines() }.toSet()
            } else {
                val dirs = File(rootfs, "var/lib/pacman/local").listFiles { f -> ours(f.name.split('-').dropLast(2).joinToString("-")) }.orEmpty()
                dirs.flatMap { AppUninstall.readable(File(it, "files")).readLines() }.filter { it.isNotEmpty() && !it.startsWith("%") }.map { "/$it" }.toSet()
            }
        }.getOrDefault(emptySet())
    }
}

/** What an item is called for the user. */
fun SyncItem.fieldName(): String? = json()?.optJSONObject("fields")?.opt("name") as? String

internal fun JSONObject.strings(key: String): List<String> =
    optJSONArray(key)?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String } }.orEmpty()
