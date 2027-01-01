package me.phie.tawc.folders

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.phie.tawc.install.ExternalBind
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.RootfsEnv
import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** A folder of another machine in a distro (notes/remote-folders.md). */
data class RemoteFolder(
    /** Made up where it was added, the same on every device. */
    val id: String,
    /** The entry id of the SSH tile whose machine it is. */
    val tile: String,
    /** On that machine; empty: where a login starts. */
    val path: String,
    /** In the distro. */
    val at: String,
    val readOnly: Boolean = false,
    /** Mounted when the first program of the distro starts. */
    val always: Boolean = false,
) {
    /** What it is called in Files. */
    val name: String get() = at.trimEnd('/').substringAfterLast('/')

    /** The same place for programs: a change of anything else needs no new binds. */
    fun sameBind(other: RemoteFolder?): Boolean = other != null && at == other.at && readOnly == other.readOnly

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("tile", tile)
        put("path", path)
        put("at", at)
        if (readOnly) put("readOnly", true)
        if (always) put("always", true)
    }

    companion object {
        /** Each takes a place in tawcroot's bind table ([ExternalBind.MAX_BINDS]). */
        const val MAX = 8

        /** The order they are shown in. */
        val BY_NAME: Comparator<RemoteFolder> = compareBy(String.CASE_INSENSITIVE_ORDER, RemoteFolder::name).thenBy { it.at }

        private val ID = Regex("[a-z0-9]{1,16}")

        fun newId(): String = ByteArray(4).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        fun fromJson(o: JSONObject?): RemoteFolder? {
            fun text(key: String) = o?.opt(key) as? String
            return RemoteFolder(
                text("id")?.takeIf(ID::matches) ?: return null,
                text("tile") ?: return null,
                text("path").orEmpty(),
                text("at")?.takeIf { isPlace(it) } ?: return null,
                o?.optBoolean("readOnly") == true,
                o?.optBoolean("always") == true,
            )
        }

        /** Whether programs of a distro can have a folder there at all. */
        fun isPlace(at: String): Boolean =
            at.length < 200 && at == cleanPlace(at) && ExternalBind("/", at).validationError() == null &&
                // The system's own folders and the home folder as a whole stay where they are.
                at.count { it == '/' } > 1 && at.substring(1).substringBefore('/') !in SYSTEM

        private val SYSTEM = setOf("bin", "boot", "dev", "etc", "lib", "lib32", "lib64", "proc", "run", "sbin", "sys", "tmp", "usr", "var")

        /** A place as it was typed: `~` is the home folder. */
        fun cleanPlace(typed: String): String {
            val t = typed.trim()
            val path = if (t == "~" || t.startsWith("~/")) RootfsEnv.GUEST_HOME + t.substring(1) else t
            return path.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/", if (path.startsWith("/")) "/" else "")
        }

        /** A folder there as it was typed: SFTP starts where a login does. */
        fun cleanPath(typed: String): String = typed.trim().let { if (it == "~" || it.startsWith("~/")) it.substring(1).trimStart('/') else it }

        /** [at] for people. */
        fun shown(at: String): String = if (at.startsWith(RootfsEnv.GUEST_HOME + "/")) "~" + at.removePrefix(RootfsEnv.GUEST_HOME) else at

        private fun inside(a: String, b: String) = a == b || a.startsWith("$b/")

        /** What is in the way of a folder at [at]: another bind there, below or above it. */
        fun inTheWay(at: String, folders: List<RemoteFolder>, binds: List<ExternalBind>): String? =
            (folders.map { it.at } + binds.map { it.guestPath.trimEnd('/') }).firstOrNull { inside(it, at) || inside(at, it) }
    }
}

/**
 * A distro's remote folders: `<distros>/<id>/folders.json`. Beside the rootfs
 * like the launcher store, and not in an export: they are about this device's
 * tiles. The local copies are in `<distros>/<id>/tawc-remote/<folder id>/`.
 */
class FolderStore(private val dirOf: (installId: String) -> File) {
    constructor(store: InstallationStore) : this(store::installationDir)
    constructor(context: Context) : this(InstallationStore(context))

    private fun file(installId: String) = File(dirOf(installId), FILE)

    fun load(installId: String): List<RemoteFolder> = synchronized(lock) { read(installId) }

    private fun read(installId: String): List<RemoteFolder> = runCatching {
        val a = JSONObject(file(installId).readText()).getJSONArray("folders")
        (0 until a.length()).mapNotNull { RemoteFolder.fromJson(a.optJSONObject(it)) }
    }.getOrElse { emptyList() }

    /** When they were last changed, 0 for never. */
    fun editedAt(installId: String): Long = file(installId).lastModified()

    fun update(installId: String, change: (List<RemoteFolder>) -> List<RemoteFolder>) {
        synchronized(lock) {
            val before = read(installId)
            val after = change(before)
            if (after == before) return
            val a = JSONArray()
            for (f in after.take(RemoteFolder.MAX)) a.put(f.toJson())
            atomicWriteText(file(installId), JSONObject().put("folders", a).toString(2))
        }
        changes.value++
    }

    /** Where [folder]'s local copies are. */
    fun base(installId: String, folder: String): File = File(copies(installId), folder)

    /** All local copies of a distro. */
    fun copies(installId: String): File = File(dirOf(installId), DIR)

    /** What programs have bound for [folder]. There from now on; always the same folder, as running programs hold on to it. */
    fun tree(installId: String, folder: String): File = File(base(installId, folder), "tree").apply { mkdirs() }

    companion object {
        const val FILE = "folders.json"
        /** tawcroot knows remote folders by this part of their path (`TAWC_REMOTE_MARK`). */
        const val DIR = "tawc-remote"

        private val lock = Any()
        private val changes = MutableStateFlow(0)

        /** Counts changes, of any distro. */
        val changed: StateFlow<Int> get() = changes
    }
}
