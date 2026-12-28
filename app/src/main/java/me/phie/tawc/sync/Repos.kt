package me.phie.tawc.sync

import me.phie.tawc.apps.AppUninstall
import me.phie.tawc.install.util.atomicWriteBytes
import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * The package repositories the user added to a distro: read, write, remove.
 * Left out are the distro's own, those an app of Install apps brings
 * along, and any with a login or on the device itself.
 */
class Repos(private val rootfs: File, private val family: String, private val fromApps: Set<String>) {

    /** Name to canonical data. [pacmanKeys] are the keys the user gave pacman, armored. */
    fun read(pacmanKeys: String? = null): Map<String, String> = when (family) {
        "debian" -> readApt()
        "arch" -> readPacman(pacmanKeys)
        else -> emptyMap()
    }.mapValues { Json.canonical(it.value) }

    /** [data] into the rootfs, which is as root here. No package manager is running. */
    fun write(name: String, data: JSONObject) {
        require(NAME.matches(name)) { "bad repository name" }
        if (family == "debian") writeApt(name, data) else if (family == "arch") writePacman(name, data)
    }

    fun remove(name: String) {
        require(NAME.matches(name)) { "bad repository name" }
        if (family == "debian") removeApt(name) else if (family == "arch") removePacman(name)
    }

    private fun file(guest: String) = File(rootfs, guest.trimStart('/'))

    private fun text(guest: String): String? = AppUninstall.readable(file(guest))
        .takeIf { it.isFile && it.length() <= MAX_TEXT }?.let { f -> runCatching { f.readText() }.getOrNull() }

    // --- apt ---------------------------------------------------------------

    private val sourcesDir = "/etc/apt/sources.list.d"

    /** False while the folder itself isn't as TAWC made it: then nothing in it counts as gone. */
    val readable: Boolean get() = when (family) {
        "debian" -> file("$sourcesDir/tawc.sources").exists()
        "arch" -> text(PACMAN_CONF)?.contains("[options]") == true
        else -> false
    }

    private fun aptFiles(): List<String> = file(sourcesDir).list().orEmpty()
        .filter { (it.endsWith(".sources") || it.endsWith(".list")) && it !in OWN_SOURCES && NAME.matches(it) }
        .filter { it.substringBeforeLast('.') !in fromApps }.sorted()

    private fun readApt(): Map<String, JSONObject> = buildMap {
        val logins = (listOf("/etc/apt/auth.conf") + file("/etc/apt/auth.conf.d").list().orEmpty().map { "/etc/apt/auth.conf.d/$it" })
            .flatMap { MACHINE.findAll(text(it).orEmpty()).map { m -> m.groupValues[1] } }
        for (name in aptFiles()) {
            val text = text("$sourcesDir/$name") ?: continue
            if (!shareable(text) || logins.any { "://$it" in text }) continue
            var paths = keyPaths(text)
            // Without a key of its own any of the trusted ones may be its.
            if (paths.isEmpty() && "BEGIN PGP" !in text) {
                paths = file(TRUSTED).list().orEmpty().filterNot { DISTRO_KEY.containsMatchIn(it) }.map { "$TRUSTED/$it" }
            }
            val keys = JSONObject()
            for (p in paths) {
                val f = AppUninstall.readable(file(p))
                if (allowedKey(p) && f.isFile && f.length() <= MAX_KEY) keys.put(p, Base64.getEncoder().encodeToString(f.readBytes()))
            }
            put(name, JSONObject().put("text", text).put("keys", keys))
        }
    }

    private fun writeApt(name: String, data: JSONObject) {
        require(name.endsWith(".sources") || name.endsWith(".list")) { "bad repository name" }
        val keys = data.optJSONObject("keys") ?: JSONObject()
        for (path in keys.keys()) {
            require(allowedKey(path)) { "bad key path" }
            val bytes = Base64.getDecoder().decode(keys.getString(path))
            require(bytes.size <= MAX_KEY) { "key too big" }
            val f = file(path)
            val have = AppUninstall.readable(f)
            if (have.isFile && have.readBytes().contentEquals(bytes)) continue
            f.parentFile?.mkdirs()
            atomicWriteBytes(f, bytes)
        }
        file(sourcesDir).mkdirs()
        atomicWriteText(file("$sourcesDir/$name"), data.getString("text"))
    }

    private fun removeApt(name: String) {
        val text = text("$sourcesDir/$name")
        file("$sourcesDir/$name").delete()
        if (text == null) return
        val used = file(sourcesDir).list().orEmpty().flatMap { keyPaths(text("$sourcesDir/$it").orEmpty()) }.toSet()
        for (p in keyPaths(text)) if (p.startsWith("$KEYRINGS/") && allowedKey(p) && p !in used) file(p).delete()
    }

    private fun keyPaths(text: String): List<String> =
        (SIGNED_BY.findAll(text) + SIGNED_BY_LIST.findAll(text)).flatMap { it.groupValues[1].split(',', ' ') }
            .map { it.trim() }.filter { it.startsWith("/") }.distinct().toList()

    private fun allowedKey(path: String): Boolean =
        listOf(KEYRINGS, "/usr/share/keyrings", TRUSTED).any { path.startsWith("$it/") && NAME.matches(path.removePrefix("$it/")) }

    // --- pacman ------------------------------------------------------------

    /** `[name]` blocks of pacman.conf, in order, each with its header line. */
    private fun sections(conf: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, StringBuilder>>()
        for (line in conf.lines()) {
            SECTION.matchEntire(line.trim())?.let { out += it.groupValues[1] to StringBuilder() }
            out.lastOrNull()?.second?.append(line)?.append('\n')
        }
        return out.map { (n, b) -> n to b.toString().trimEnd() + "\n" }
    }

    private fun settings(block: String): String =
        block.lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.joinToString("\n") + "\n"

    private fun includes(block: String): List<String> = INCLUDE.findAll(block).map { it.groupValues[1].trim() }.toList()

    private fun customSections(): List<Pair<String, String>> = sections(text(PACMAN_CONF).orEmpty())
        .map { (n, b) -> n to settings(b) }
        .filter { (n, b) -> n != "options" && n !in OWN_REPOS && n !in fromApps && NAME.matches(n) && includes(b) != listOf(MIRRORLIST) }

    /** Whether [read] needs the keys the user gave pacman. */
    val hasPacmanRepos: Boolean get() = family == "arch" && customSections().isNotEmpty()

    private fun readPacman(keys: String?): Map<String, JSONObject> = buildMap {
        for ((name, block) in customSections()) {
            val files = JSONObject()
            var ok = shareable(block)
            for (path in includes(block)) {
                val text = path.takeIf(::allowedInclude)?.let(::text)
                if (text == null || !shareable(text)) ok = false else files.put(path, text)
            }
            if (!ok) continue
            put(name, JSONObject().put("text", block).put("files", files).apply {
                keys?.ifBlank { null }?.let { put("keys", it) }
            })
        }
    }

    private fun writePacman(name: String, data: JSONObject) {
        val block = settings(data.getString("text"))
        require(sections(block).map { it.first } == listOf(name) && name !in OWN_REPOS && name != "options") { "bad repository" }
        val files = data.optJSONObject("files") ?: JSONObject()
        for (path in files.keys()) {
            require(allowedInclude(path)) { "bad include" }
            atomicWriteText(file(path), files.getString(path))
        }
        val conf = requireNotNull(text(PACMAN_CONF)) { "no pacman.conf" }
        atomicWriteText(file(PACMAN_CONF), without(conf, name).trimEnd() + "\n\n" + block)
    }

    private fun removePacman(name: String) {
        val conf = text(PACMAN_CONF) ?: return
        val left = without(conf, name)
        if (left != conf) atomicWriteText(file(PACMAN_CONF), left)
    }

    private fun without(conf: String, name: String): String {
        val out = StringBuilder()
        var skip = false
        for (line in conf.trimEnd('\n').lines()) {
            SECTION.matchEntire(line.trim())?.let { skip = it.groupValues[1] == name }
            if (!skip) out.append(line).append('\n')
        }
        return out.toString()
    }

    private fun allowedInclude(path: String): Boolean =
        path.startsWith("/etc/pacman.d/") && path != MIRRORLIST && NAME.matches(path.removePrefix("/etc/pacman.d/"))

    /** No login in an address, and nothing that is only on this device. */
    private fun shareable(text: String): Boolean = !LOGIN.containsMatchIn(text) && !LOCAL.containsMatchIn(text)

    companion object {
        private const val MAX_TEXT = 256 * 1024L
        private const val MAX_KEY = 512 * 1024L
        private const val KEYRINGS = "/etc/apt/keyrings"
        private const val TRUSTED = "/etc/apt/trusted.gpg.d"
        private const val PACMAN_CONF = "/etc/pacman.conf"
        private const val MIRRORLIST = "/etc/pacman.d/mirrorlist"
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,99}")
        private val OWN_SOURCES = setOf("tawc.sources", "debian.sources", "ubuntu.sources")
        private val OWN_REPOS = setOf(
            "core", "extra", "community", "multilib", "alarm", "aur", "core-testing", "extra-testing", "multilib-testing",
            "testing", "community-testing", "core-staging", "extra-staging", "multilib-staging",
        )
        private val DISTRO_KEY = Regex("^(debian-archive|ubuntu-keyring|ubuntu-archive)")
        private val SIGNED_BY = Regex("(?im)^Signed-By:[ \\t]*(/.*)$")
        private val SIGNED_BY_LIST = Regex("signed-by=([^\\s\\]]+)")
        private val MACHINE = Regex("(?m)^\\s*machine\\s+(?:https?://)?([^\\s/]+)")
        private val LOGIN = Regex("[a-z0-9+.-]+://[^/\\s]*@", RegexOption.IGNORE_CASE)
        private val LOCAL = Regex("\\b(file|cdrom|copy):", RegexOption.IGNORE_CASE)
        private val SECTION = Regex("\\[([^]]+)]")
        private val INCLUDE = Regex("(?m)^Include\\s*=\\s*(.+)$")

        /** Names of the repositories the scripts of Install apps add. */
        fun namesIn(scripts: Collection<String>): Set<String> =
            scripts.flatMap { s -> Regex("tawc_(?:apt|pacman)_repo ([A-Za-z0-9._-]+)").findAll(s).map { it.groupValues[1] } }.toSet()
    }
}
