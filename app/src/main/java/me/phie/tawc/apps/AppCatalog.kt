package me.phie.tawc.apps

import android.content.Context
import android.util.Log
import me.phie.tawc.AssetLists
import me.phie.tawc.AppPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * One app the Install apps screen offers (notes/app-installer.md):
 * `assets/apps/<id>/app.json` plus which `<family>.sh` scripts exist.
 */
data class CatalogApp(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val tag: String?,
    val needs: List<String>,
    /** family -> guest paths; any one existing means installed. */
    val installed: Map<String, List<String>>,
    /** family -> MB on disk. */
    val size: Map<String, Int>,
    /** Families with a script (and `remove`, `cleanup` when present). */
    val scripts: Set<String>,
    /** Guest paths of desktop files the app's scripts write themselves
     *  (not a package's); uninstalling one of those runs `remove.sh`. */
    val desktop: List<String> = emptyList(),
    /** Distro keys (`Distro.key`) the family script can't serve, e.g. no such package in Ubuntu. */
    val skip: Set<String> = emptySet(),
    /** family -> the packages its script names (`packages=(...)`). */
    val packages: Map<String, List<String>> = emptyMap(),
) {
    /** The package that is this app in [family]; null for one from outside the package manager ([removable]). */
    fun mainPackage(family: String): String? = when {
        removable || family !in scripts -> null
        packages[family].isNullOrEmpty() || id in packages.getValue(family) -> id
        else -> packages.getValue(family).first()
    }

    /** Offered for [family]; with [distroKey], not when that distro is in [skip]. */
    fun supports(family: String, distroKey: String? = null): Boolean =
        family in scripts && !installed[family].isNullOrEmpty() && distroKey !in skip

    /** Has a `remove.sh` for what it installs outside the package manager. */
    val removable: Boolean get() = "remove" in scripts

    /** Installed in [rootfs]: any listed path exists (symlinks not followed). */
    fun isInstalledIn(rootfs: File, family: String): Boolean =
        installed[family].orEmpty().any { exists(File(rootfs, it.trimStart('/'))) }

    private fun exists(f: File): Boolean = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)
}

object AppCatalog {
    private const val TAG = "tawc"
    const val ASSET_DIR = "apps"

    /** Guest path of the scripts ([syncGuestFiles] puts them there). */
    const val GUEST_DIR = "/usr/share/tawc/apps"

    /** Written by the run's command line when run.sh ends (rootfs-relative). */
    const val DONE_FILE = "tmp/tawc-install-apps.done"

    /** Display order of categories. */
    val CATEGORIES = listOf("browsers", "office", "media", "internet", "utilities", "fonts")

    /** Every app in the APK, sorted by category then name. */
    fun load(context: Context): List<CatalogApp> {
        val assets = context.assets
        val ids = AssetLists.of(context, ASSET_DIR).filter { !it.startsWith("_") && !it.contains('.') }
        val apps = ids.mapNotNull { id ->
            try {
                val files = AssetLists.of(context, "$ASSET_DIR/$id").toSet()
                if ("app.json" !in files) return@mapNotNull null
                fun text(name: String) = assets.open("$ASSET_DIR/$id/$name").use { it.readBytes().decodeToString() }
                parse(id, text("app.json"), files, FAMILIES.filter { "$it.sh" in files }.associateWith { text("$it.sh") })
            } catch (t: Throwable) {
                Log.w(TAG, "apps: bad entry $id", t)
                null
            }
        }
        return sorted(apps)
    }

    fun sorted(apps: List<CatalogApp>): List<CatalogApp> =
        apps.sortedWith(
            compareBy<CatalogApp> { CATEGORIES.indexOf(it.category).let { i -> if (i < 0) CATEGORIES.size else i } }
                .thenBy { it.name.lowercase() },
        )

    /** The families with install scripts of their own. */
    val FAMILIES = listOf("debian", "arch")

    private val PACKAGES = Regex("(?m)^packages(?:_[a-z]+)?=\\(([^)]*)\\)")

    /**
     * One `app.json`; [files] are the entry's file names (scripts), [scripts]
     * the text of its install scripts by family. Null if malformed.
     */
    fun parse(id: String, json: String, files: Set<String>, scripts: Map<String, String> = emptyMap()): CatalogApp? {
        val o = JSONObject(json)
        val name = o.optString("name").takeIf { it.isNotBlank() } ?: return null
        return CatalogApp(
            id = id,
            name = name,
            description = o.optString("description"),
            category = o.optString("category", "utilities"),
            tag = o.optString("tag").takeIf { it.isNotBlank() },
            needs = o.optJSONArray("needs")?.strings().orEmpty(),
            installed = o.optJSONObject("installed")?.let { inst ->
                inst.keys().asSequence().associateWith { inst.optJSONArray(it)?.strings().orEmpty() }
            }.orEmpty(),
            size = o.optJSONObject("size")?.let { sz ->
                sz.keys().asSequence().associateWith { sz.optInt(it) }
            }.orEmpty(),
            scripts = files.filter { it.endsWith(".sh") }.map { it.removeSuffix(".sh") }.toSet(),
            desktop = o.optJSONArray("desktop")?.strings().orEmpty(),
            skip = o.optJSONArray("skip")?.strings().orEmpty().toSet(),
            packages = scripts.mapValues { (_, text) ->
                PACKAGES.find(text)?.groupValues?.get(1)?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
            },
        )
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    /**
     * [selected] plus everything they need, needs first, otherwise in
     * catalog order; ids already installed ([installed]) are left out.
     */
    fun installOrder(apps: List<CatalogApp>, selected: Set<String>, installed: Set<String> = emptySet()): List<String> {
        val byId = apps.associateBy { it.id }
        val out = LinkedHashSet<String>()
        fun add(id: String, seen: Set<String>) {
            if (id in out || id in installed || id in seen) return
            val app = byId[id] ?: return
            for (n in app.needs) add(n, seen + id)
            out += id
        }
        for (app in apps) if (app.id in selected) add(app.id, emptySet())
        return out.toList()
    }

    /** Ids the [selected] apps pull in that aren't selected themselves (shown ticked and locked). */
    fun pulledIn(apps: List<CatalogApp>, selected: Set<String>, installed: Set<String>): Map<String, List<String>> {
        val byId = apps.associateBy { it.id }
        val out = LinkedHashMap<String, MutableList<String>>()
        for (app in apps) {
            if (app.id !in selected) continue
            for (n in app.needs) {
                if (n in installed || byId[n] == null) continue
                out.getOrPut(n) { mutableListOf() } += app.name
            }
        }
        return out
    }

    /** The terminal command: run.sh, then the done marker, keeping run.sh's exit status. */
    fun command(family: String, ids: List<String>): String {
        require(family.matches(SAFE) && ids.all { it.matches(SAFE) }) { "bad id" }
        return "bash $GUEST_DIR/run.sh $family ${ids.joinToString(" ")}; __s=\$?; : > /$DONE_FILE; (exit \$__s)"
    }

    private val SAFE = Regex("[a-z0-9][a-z0-9-]*")

    /** Copy the scripts to `<appData>/share/apps`, the guest's [GUEST_DIR]. Blocking. */
    fun syncGuestFiles(context: Context) {
        val dest = File(AppPaths.from(context).shareDir, ASSET_DIR)
        val wanted = HashSet<String>()
        fun copy(path: String) {
            val children = AssetLists.of(context, path)
            if (children.isEmpty()) {
                if (path.endsWith(".png")) return
                val rel = path.removePrefix("$ASSET_DIR/")
                wanted += rel
                val bytes = context.assets.open(path).use { it.readBytes() }
                val f = File(dest, rel)
                if (f.isFile && f.readBytes().contentEquals(bytes)) return
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            } else {
                for (c in children) copy("$path/$c")
            }
        }
        copy(ASSET_DIR)
        // Scripts of apps a newer APK dropped (the tree is two levels deep).
        for (top in dest.listFiles().orEmpty()) {
            if (top.isDirectory) {
                for (f in top.listFiles().orEmpty()) if (f.isFile && "${top.name}/${f.name}" !in wanted) f.delete()
                if (top.list().isNullOrEmpty()) top.delete()
            } else if (top.name !in wanted) {
                top.delete()
            }
        }
    }
}
