package me.phie.tawc.launcher

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.util.atomicWriteBytes
import me.phie.tawc.install.util.atomicWriteText
import me.phie.tawc.syncthing.SyncthingPage
import me.phie.tawc.terminal.SshLogin
import me.phie.tawc.terminal.SshPasswords
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TerminalChoices
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException

/**
 * One entry's TAWC-side fields in `entries.json`, all optional. As an
 * override, a present field replaces the scanned value; as a shortcut,
 * the fields are the whole entry. [extra] keeps fields this build
 * doesn't know (key → JSON text), so an older app doesn't drop a newer
 * one's data on rewrite.
 */
data class EntryFields(
    val name: String? = null,
    val comment: String? = null,
    val exec: String? = null,
    val terminal: Boolean? = null,
    /** Theme name or in-rootfs path, like `Icon=`. */
    val icon: String? = null,
    /** File name under `launcher/icons/`; wins over [icon]. */
    val iconFile: String? = null,
    /** Exported before `exec` at launch. */
    val env: Map<String, String>? = null,
    /** The Graphics choice ([GraphicsChoice.key]). */
    val graphics: String? = null,
    /** [me.phie.tawc.PointerEmulation.key]. */
    val pointer: String? = null,
    /** What the pen is ([me.phie.tawc.levels.RunChoices.penKey]). */
    val pen: String? = null,
    /** [StartFullscreen.key]. */
    val fullscreen: String? = null,
    /** The screen stays on while the app's window is visible. */
    val keepScreenOn: Boolean? = null,
    /** A launch shows the keyboard for a field the program focuses before the first tap. */
    val keyboardAtStart: Boolean? = null,
    /** The old "GPU (trial)" checkbox ([GraphicsChoice.of]); no longer written. */
    val zinkGpu: Boolean? = null,
    /** The floating keyboard button ([KeyboardButtonMode.key]). */
    val keyboardButton: String? = null,
    /** What differs from its distro's battery choices. */
    val battery: BatterySettings? = null,
    /** What differs from its distro's display choices. */
    val display: DisplaySettings? = null,
    /** A shortcut to a website; [exec] is then only what an older app runs. */
    val web: WebApp? = null,
    /** How its terminal window looks; for the Terminal tile, all of them. */
    val term: TerminalChoices? = null,
    /** A shortcut to an SSH connection; [exec] is then only what an older app runs. */
    val ssh: SshTile? = null,
    /** Opening it asks for the fingerprint or screen lock ([me.phie.tawc.lock.DistroLock]). */
    val locked: Boolean? = null,
    /** With [locked]: so does coming back to its window ([me.phie.tawc.lock.LockCover]). */
    val lockAgain: Boolean? = null,
    /** The user's own [TileGroup] it is in; null, or one that is gone: the one of its kind. */
    val group: String? = null,
    val hidden: Boolean? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean get() = this == EntryFields()

    /** Everything as the program came, but where it is on Apps (and what this build doesn't know). */
    fun reset() = EntryFields(group = group, hidden = hidden, extra = extra)

    /** Copy with [field] set to [value] (null clears it). Throws
     *  [IllegalArgumentException] for an unknown field or a value of
     *  the wrong type. */
    fun with(field: String, value: Any?): EntryFields {
        fun str() = value?.let { it as? String ?: bad(field, value) }
        fun bool() = value?.let { it as? Boolean ?: bad(field, value) }
        return when (field) {
            "name" -> copy(name = str())
            "comment" -> copy(comment = str())
            "exec" -> copy(exec = str())
            "terminal" -> copy(terminal = bool())
            "icon" -> copy(icon = str())
            "iconFile" -> copy(iconFile = str())
            "env" -> copy(env = value?.let { v ->
                (v as? Map<*, *> ?: bad(field, v)).entries.associate { (k, x) ->
                    (k as? String ?: bad(field, v)) to (x as? String ?: bad(field, v))
                }
            })
            "graphics" -> copy(graphics = str())
            "pointer" -> copy(pointer = str())
            "pen" -> copy(pen = str())
            "fullscreen" -> copy(fullscreen = str())
            "keepScreenOn" -> copy(keepScreenOn = bool())
            "keyboardAtStart" -> copy(keyboardAtStart = bool())
            "zinkGpu" -> copy(zinkGpu = bool())
            "keyboardButton" -> copy(keyboardButton = str())
            "battery" -> copy(battery = value?.let { it as? BatterySettings ?: bad(field, it) })
            "display" -> copy(display = value?.let { it as? DisplaySettings ?: bad(field, it) })
            "web" -> copy(web = value?.let { it as? WebApp ?: bad(field, it) })
            "term" -> copy(term = value?.let { it as? TerminalChoices ?: bad(field, it) })
            "ssh" -> copy(ssh = value?.let { it as? SshTile ?: bad(field, it) })
            "locked" -> copy(locked = bool())
            "lockAgain" -> copy(lockAgain = bool())
            "group" -> copy(group = str())
            "hidden" -> copy(hidden = bool())
            else -> throw IllegalArgumentException("unknown entry field '$field'")
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        for ((k, v) in extra) put(k, JSONTokener(v).nextValue())
        name?.let { put("name", it) }
        comment?.let { put("comment", it) }
        exec?.let { put("exec", it) }
        terminal?.let { put("terminal", it) }
        icon?.let { put("icon", it) }
        iconFile?.let { put("iconFile", it) }
        env?.let { put("env", JSONObject(it.toSortedMap())) }
        graphics?.let { put("graphics", it) }
        pointer?.let { put("pointer", it) }
        pen?.let { put("pen", it) }
        fullscreen?.let { put("fullscreen", it) }
        keepScreenOn?.let { put("keepScreenOn", it) }
        keyboardAtStart?.let { put("keyboardAtStart", it) }
        zinkGpu?.let { put("zinkGpu", it) }
        keyboardButton?.let { put("keyboardButton", it) }
        battery?.let { put("battery", it.toJson()) }
        display?.let { put("display", it.toJson()) }
        web?.let { put("web", it.toJson()) }
        term?.let { put("term", it.toJson()) }
        ssh?.let { put("ssh", it.toJson()) }
        locked?.let { put("locked", it) }
        lockAgain?.let { put("lockAgain", it) }
        group?.let { put("group", it) }
        hidden?.let { put("hidden", it) }
    }

    companion object {
        val FIELDS = listOf(
            "name", "comment", "exec", "terminal", "icon", "iconFile", "env", "graphics", "pointer", "pen", "fullscreen",
            "keepScreenOn", "keyboardAtStart", "zinkGpu", "keyboardButton", "battery", "display", "web",
            "term", "ssh", "locked", "lockAgain", "group", "hidden",
        )

        private fun bad(field: String, value: Any?): Nothing =
            throw IllegalArgumentException("bad value for '$field': $value")

        /** Wrongly typed known fields are dropped, not kept as extra. */
        fun fromJson(o: JSONObject): EntryFields {
            fun str(k: String) = o.opt(k) as? String
            fun bool(k: String) = o.opt(k) as? Boolean
            return EntryFields(
                name = str("name"),
                comment = str("comment"),
                exec = str("exec"),
                terminal = bool("terminal"),
                icon = str("icon"),
                iconFile = str("iconFile"),
                env = o.optJSONObject("env")?.let { e ->
                    buildMap { for (k in e.keys()) (e.opt(k) as? String)?.let { put(k, it) } }
                },
                graphics = str("graphics"),
                pointer = str("pointer"),
                pen = str("pen"),
                fullscreen = str("fullscreen"),
                keepScreenOn = bool("keepScreenOn"),
                keyboardAtStart = bool("keyboardAtStart"),
                zinkGpu = bool("zinkGpu"),
                keyboardButton = str("keyboardButton"),
                battery = BatterySettings.fromJson(o.optJSONObject("battery")),
                display = DisplaySettings.fromJson(o.optJSONObject("display")),
                web = WebApp.fromJson(o.optJSONObject("web")),
                term = TerminalChoices.fromJson(o.optJSONObject("term")),
                ssh = SshTile.fromJson(o.optJSONObject("ssh")),
                locked = bool("locked"),
                lockAgain = bool("lockAgain"),
                group = str("group"),
                hidden = bool("hidden"),
                extra = buildMap { for (k in o.keys()) if (k !in FIELDS) put(k, jsonText(o.get(k))) },
            )
        }

        /** A value from [JSONObject.get] as JSON text. */
        internal fun jsonText(v: Any): String = if (v is String) JSONObject.quote(v) else v.toString()
    }
}

/**
 * `<distros>/<id>/launcher/entries.json`: field [overrides] on scanned
 * entries and TAWC [shortcuts], by entry id. See notes/launcher.md
 * ("Entry store"). Immutable; changes go through [LauncherStore.update].
 */
data class LauncherEntries(
    val version: Int = VERSION,
    /** 1 once [LauncherStore]'s migration ran for this install. */
    val migrated: Int = 0,
    val overrides: Map<String, EntryFields> = emptyMap(),
    val shortcuts: Map<String, EntryFields> = emptyMap(),
    /** The SSH tile that was last saved with an entry machine ([lastEntryMachine]). */
    val lastEntry: String? = null,
    /** The groups of Apps in their order; empty until one was made, moved or renamed. Read [allGroups]. */
    val groups: List<TileGroup> = emptyList(),
    /** Unknown top-level keys, as JSON text. */
    val extra: Map<String, String> = emptyMap(),
) {
    /**
     * Set [field] of [id] to [value] (null clears it): in the shortcut
     * when [id] is one, else in its override. Built-ins take `hidden` and
     * `group` only, but for an [LauncherEntry.Builtin.editable] one. An
     * override left empty is dropped.
     */
    fun withField(id: String, field: String, value: Any?): LauncherEntries {
        shortcuts[id]?.let { return copy(shortcuts = shortcuts + (id to it.with(field, value))) }
        require(LauncherEntry.Builtin.fromId(id)?.editable != false || field == "hidden" || field == "group") {
            "built-in '$id' takes hidden and group only"
        }
        return withOverride(id, (overrides[id] ?: EntryFields()).with(field, value))
    }

    fun withOverride(id: String, fields: EntryFields): LauncherEntries =
        copy(overrides = if (fields.isEmpty) overrides - id else overrides + (id to fields))

    fun withShortcut(id: String, fields: EntryFields) = copy(shortcuts = shortcuts + (id to fields))

    fun withoutShortcut(id: String) = copy(shortcuts = shortcuts - id)

    /** Every group of Apps in its order. */
    val allGroups: List<TileGroup> get() = TileGroup.arranged(groups, groups.map { it.id })

    /** Renames the group [id], or adds it before all others. */
    fun withGroup(id: String, name: String?): LauncherEntries {
        val all = allGroups
        val new = TileGroup(id, name)
        return copy(groups = if (all.any { it.id == id }) all.map { if (it.id == id) new else it } else listOf(new) + all)
    }

    /** Deletes one of the user's own; its tiles are back with those of their kind. */
    fun withoutGroup(id: String): LauncherEntries =
        copy(groups = allGroups.filter { it.id != id || !it.own }).inGroup((overrides + shortcuts).filterValues { it.group == id }.keys, null)

    fun withGroupOrder(order: List<String>): LauncherEntries = copy(groups = TileGroup.arranged(allGroups, order))

    /** Puts [tiles] into the group [id] of the user's own; null: with those of their kind. */
    fun inGroup(tiles: Collection<String>, id: String?): LauncherEntries =
        // A tile of the user's own may be gone meanwhile, deleted on another device.
        tiles.filter { it in shortcuts || !it.startsWith(SHORTCUT_PREFIX) }.fold(this) { s, tile -> s.withField(tile, "group", id) }

    /** With the tiles of each group in the one that took its place. */
    fun regrouped(into: Map<String, String>): LauncherEntries =
        into.entries.fold(this) { s, (from, to) -> s.inGroup((s.overrides + s.shortcuts).filterValues { it.group == from }.keys, to) }

    /** [lockedAs]: the name of its tile, if that has a lock. */
    class LastEntry(val login: SshLogin, val lockedAs: String?)

    /** The entry machine last given for an SSH tile, to start the next one from. */
    fun lastEntryMachine(passwords: (String) -> SshSecrets): LastEntry? {
        val tiles = shortcuts.mapNotNull { (id, f) -> f.ssh?.takeIf { it.hasEntry }?.let { id to it } }
        val (id, tile) = tiles.firstOrNull { it.first == lastEntry } ?: tiles.firstOrNull() ?: return null
        val login = tile.entryMachine(passwords(id)) ?: return null
        return LastEntry(login, lockedAs = shortcuts.getValue(id).let { f -> (f.name ?: id).takeIf { f.locked == true } })
    }

    /** A free `tawc:app:<slug>` id for a shortcut named [name]. */
    fun newShortcutId(name: String): String {
        val slug = Installation.slugifyLabel(name) ?: "app"
        var id = "$SHORTCUT_PREFIX$slug"
        var n = 2
        while (id in shortcuts) id = "$SHORTCUT_PREFIX$slug-${n++}"
        return id
    }

    /** What TAWC stores about [id], if anything. */
    fun fields(id: String): EntryFields? = shortcuts[id] ?: overrides[id]

    fun isHidden(id: String): Boolean = (shortcuts[id] ?: overrides[id])?.hidden == true

    /** `iconFile` names some entry uses. */
    fun referencedIcons(): Set<String> =
        (overrides.values + shortcuts.values).mapNotNull { it.iconFile }.toSet()

    fun toJson(): String = JSONObject().apply {
        for ((k, v) in extra) put(k, JSONTokener(v).nextValue())
        put("version", version)
        put("migrated", migrated)
        lastEntry?.let { put("lastEntry", it) }
        if (groups.isNotEmpty()) {
            put("groups", JSONArray().apply { for (g in groups) put(JSONObject().put("id", g.id).apply { g.name?.let { put("name", it) } }) })
        }
        put("overrides", JSONObject().apply { for ((k, v) in overrides.toSortedMap()) put(k, v.toJson()) })
        put("shortcuts", JSONObject().apply { for ((k, v) in shortcuts.toSortedMap()) put(k, v.toJson()) })
    }.toString(2)

    companion object {
        const val VERSION = 1
        const val SHORTCUT_PREFIX = "tawc:app:"
        private val KEYS = setOf("version", "migrated", "overrides", "shortcuts", "lastEntry", "groups")

        /** Throws [IllegalArgumentException] for a newer [version] or
         *  text that isn't a JSON object. */
        fun parse(text: String): LauncherEntries {
            val o = try {
                JSONObject(text)
            } catch (e: org.json.JSONException) {
                throw IllegalArgumentException("bad entries.json: ${e.message}")
            }
            val version = o.optInt("version", VERSION)
            require(version <= VERSION) {
                "entries.json version $version is newer than supported $VERSION (written by a newer app version?)"
            }
            fun map(key: String): Map<String, EntryFields> = o.optJSONObject(key)?.let { m ->
                buildMap { for (k in m.keys()) m.optJSONObject(k)?.let { put(k, EntryFields.fromJson(it)) } }
            } ?: emptyMap()
            return LauncherEntries(
                version = version,
                migrated = o.optInt("migrated", 0),
                overrides = map("overrides"),
                shortcuts = map("shortcuts"),
                lastEntry = o.opt("lastEntry") as? String,
                groups = o.optJSONArray("groups")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val g = a.optJSONObject(i) ?: return@mapNotNull null
                        TileGroup((g.opt("id") as? String)?.ifEmpty { null } ?: return@mapNotNull null, (g.opt("name") as? String)?.let(TileGroup::cleanName))
                            .takeIf { it.name != null || !it.own }
                    }
                }.orEmpty(),
                extra = buildMap {
                    for (k in o.keys()) if (k !in KEYS) put(k, EntryFields.jsonText(o.get(k)))
                },
            )
        }
    }
}

/**
 * Owner of every write to an install's launcher store,
 * `<distros>/<id>/launcher/` (`entries.json` + `icons/`): an app-owned
 * sibling of the rootfs, so it works for every method, travels with
 * exports and goes away on uninstall. Writes are an atomic rename,
 * read-modify-write under a per-install lock ([update]), like
 * [InstallationStore.update]. The Rust scan only reads it.
 *
 * The first [load] of an install runs [LauncherMigration] (metadata
 * fields and TAWC-written `.desktop` files from older versions).
 */
class LauncherStore internal constructor(
    private val installDir: (String) -> File,
    private val legacy: LauncherMigration.Legacy,
    private val scanShadows: (rootfs: File) -> Map<String, String>,
    private val rasterize: (src: File, dst: File, px: Int) -> Boolean,
    private val sealPasswords: SshPasswords.Seal = SshPasswords.KeystoreSeal,
) {
    constructor(context: Context) : this(InstallationStore(context))

    constructor(installs: InstallationStore) : this(
        installs::installationDir,
        LauncherMigration.InstallationLegacy(installs),
        ::scanShadows,
        ::nativeRasterize,
    )

    fun dir(id: String) = File(installDir(id), "launcher")
    fun file(id: String) = File(dir(id), "entries.json")
    fun iconsDir(id: String) = File(dir(id), "icons")
    fun rootfs(id: String) = File(installDir(id), "rootfs")

    /**
     * [id]'s store, migrated. Null when the slot has no metadata (gone,
     * or mid-uninstall) or the file is unreadable or from a newer app.
     */
    fun load(id: String): LauncherEntries? = synchronized(lockFor(id)) {
        try {
            loadLocked(id)
        } catch (e: Exception) {
            Log.w(TAG, "launcher store for '$id': $e")
            null
        }
    }

    /** What TAWC stores about the entry [entryId] that a window in the
     *  distro [id] was opened for: Syncthing's page can be in another one's
     *  browser, but its tile is where Syncthing runs. */
    fun fields(id: String, entryId: String): EntryFields? {
        val owner = SyncthingPage.installOf(id, entryId) ?: return load(id)?.fields(entryId)
        return if (Installation.isValidId(owner)) load(owner)?.fields(LauncherEntry.Builtin.SYNCTHING.id) else null
    }

    /**
     * Read-modify-write [id]'s store. With [icon] (PNG bytes, name slug)
     * the icon is added to `icons/` first and its file name passed to
     * [mutate]. [mutate] returns the store to write, or null to abort.
     * Icon files no entry references afterwards are deleted. Returns the
     * written store, or null when nothing was written. Throws
     * [IOException] on a failed write and [IllegalArgumentException]
     * from [mutate].
     */
    fun update(
        id: String,
        icon: Pair<ByteArray, String>? = null,
        mutate: (LauncherEntries, iconFile: String?) -> LauncherEntries?,
    ): LauncherEntries? = synchronized(lockFor(id)) {
        val cur = try {
            loadLocked(id)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "launcher store for '$id': $e")
            null
        } ?: return null
        val iconFile = icon?.let { (bytes, slug) -> addIcon(id, bytes, slug) }
        val next = mutate(cur, iconFile) ?: return null
        save(id, next)
        next
    }

    /**
     * [block] with [id]'s store, under its lock, for sync (notes/sync.md):
     * it adds any number of icons and writes at most once. False when there
     * is no store to be had, as in [load].
     */
    fun edit(id: String, block: (Editor) -> Unit): Boolean = synchronized(lockFor(id)) {
        val f = file(id)
        val editedAt = if (f.exists()) f.lastModified() else null
        val cur = try {
            loadLocked(id)
        } catch (e: Exception) {
            Log.w(TAG, "launcher store for '$id': $e")
            null
        } ?: return false
        block(Editor(id, cur, editedAt))
        true
    }

    inner class Editor internal constructor(
        private val id: String,
        val entries: LauncherEntries,
        /** When the store was last written; null: it wasn't there. */
        val editedAt: Long?,
    ) {
        fun icon(name: String): File = File(iconsDir(id), name)

        /** Adds a PNG; its file name in `icons/`. */
        fun addIcon(bytes: ByteArray, slug: String): String = addIcon(id, bytes, slug)

        fun write(next: LauncherEntries) = save(id, next)
    }

    private fun loadLocked(id: String): LauncherEntries? {
        if (!legacy.exists(id)) return null
        val f = file(id)
        val cur = if (f.exists()) LauncherEntries.parse(f.readText()) else LauncherEntries()
        if (cur.migrated >= 1) return cur
        return LauncherMigration.run(this, id, cur, legacy, scanShadows, rasterize)
    }

    /** Write [entries] and prune unreferenced icons. Caller holds the lock. */
    internal fun save(id: String, entries: LauncherEntries) {
        dir(id).mkdirs()
        atomicWriteText(file(id), entries.toJson())
        mutableWrites.value++
        val keep = entries.referencedIcons()
        iconsDir(id).listFiles()?.forEach { if (it.name !in keep) it.delete() }
        passwords(id).retain(entries.shortcuts.filterValues { it.ssh != null }.keys)
    }

    /** The passwords of [id]'s SSH tiles. */
    fun passwords(id: String) = SshPasswords(File(installDir(id), SshPasswords.FILE), sealPasswords)

    /** Store [bytes] (a PNG) as `<slug>.png`, `-2`, … reusing a file
     *  with identical bytes. Returns the file name. */
    internal fun addIcon(id: String, bytes: ByteArray, slug: String): String {
        val dir = iconsDir(id).apply { mkdirs() }
        val name = IconImport.chooseName(slug, bytes) { File(dir, it).takeIf { f -> f.isFile }?.readBytes() }
        val f = File(dir, name)
        if (!f.isFile) atomicWriteBytes(f, bytes)
        return name
    }

    companion object {
        private const val TAG = "tawc"

        /** Bumped after every store write, so open windows can follow a
         *  changed setting. */
        val writes: StateFlow<Int> get() = mutableWrites
        private val mutableWrites = MutableStateFlow(0)

        /** Process-global, like [InstallationStore]'s: instances are
         *  made ad hoc. */
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

        /** Winning entry path → the copy it shadows, from a scan. */
        private fun scanShadows(rootfs: File): Map<String, String> =
            LauncherEntry.scan(rootfs.path).associate { it.path to it.shadows }

        private fun nativeRasterize(src: File, dst: File, px: Int): Boolean =
            runCatching { NativeBridge.nativeRasterizeIcon(src.path, dst.path, px) }.getOrDefault(false)
    }
}
