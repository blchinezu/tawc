package me.phie.tawc.launcher

import android.content.Context
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.TawcrootMethod
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One launchable entry of a distro: a scanned `.desktop` file with the
 * [LauncherStore]'s field overrides applied, a store shortcut, or one
 * of the app's [builtin]s (added Kotlin-side, [withBuiltins]). Mirrors
 * the JSON shape returned by [NativeBridge.nativeLauncherScan] — the
 * Rust scanner is the source of truth for what counts as launchable
 * (Type=Application, not NoDisplay/Hidden, has Exec) and does the merge.
 */
data class LauncherEntry(
    /** Filename minus `.desktop`, or the shortcut's store key. */
    val id: String,
    val name: String,
    val comment: String,
    /** Exec line; a scanned one has field codes (`%f`, `%u`, …) stripped. */
    val exec: String,
    val terminal: Boolean,
    /**
     * Absolute path to a PNG icon file inside the rootfs, or empty if
     * none was findable. The Rust scanner only ever returns PNGs (Android
     * can't decode SVG natively); SVG-only icons end up empty here and
     * the row renders without an icon.
     */
    val iconPath: String,
    /** Absolute host path of the `.desktop` file; empty for shortcuts
     *  and built-ins. */
    val path: String = "",
    /** Path of the lower-priority copy of this id the scan hid, or empty. */
    val shadows: String = "",
    /** Effective `Icon=` value (theme name or in-rootfs path). */
    val icon: String = "",
    /** Effective store icon file name (`launcher/icons/`), or empty. */
    val iconFile: String = "",
    val source: Source = Source.DESKTOP,
    /** Store fields applied over the scanned file (`hidden` and `group` excluded). */
    val overridden: Set<String> = emptySet(),
    /** Scanned value of each overridden `name`/`comment`/`exec`/`icon`
     *  (and `terminal`, as `"true"`/`"false"`). */
    val packaged: Map<String, String> = emptyMap(),
    val hidden: Boolean = false,
    /** [EntryFields.group], by [list] and [find]. */
    val group: String? = null,
    /** Exported before [exec] at launch. */
    val env: Map<String, String> = emptyMap(),
    /** The Graphics choice's [GraphicsChoice.key], or null for Default. */
    val graphics: String? = null,
    /** [me.phie.tawc.PointerEmulation.key] override, or null. */
    val pointer: String? = null,
    /** [StartFullscreen.key], or null for a normal window. */
    val fullscreen: String? = null,
    /** The screen stays on while the app's window is visible; null: as the level above has it. */
    val keepScreenOn: Boolean? = null,
    /** A launch shows the keyboard for a text field the program focuses
     *  by itself before the first tap ([me.phie.tawc.compositor.KeyboardGate]);
     *  null: as the level above has it. */
    val keyboardAtStart: Boolean? = null,
    /** The old "GPU (trial)" checkbox (1.33 to 1.37), read into the
     *  Graphics choice ([GraphicsChoice.of]) and dropped on the next save. */
    val zinkGpu: Boolean? = null,
    /** The floating keyboard button ([KeyboardButtonMode.key]); null is automatic. */
    val keyboardButton: String? = null,
    /** The `.desktop` file says it is a web browser ([DefaultBrowser]). */
    val browser: Boolean = false,
    /** The `.desktop` file's `Categories=` and `MimeType=` ([FileDefaults]). */
    val categories: List<String> = emptyList(),
    val mimeTypes: List<String> = emptyList(),
    /** A website as an app ([WebApps]). */
    val web: WebApp? = null,
    val builtin: Builtin? = null,
) {
    enum class Source { DESKTOP, SHORTCUT, BUILTIN }

    /** The scanned value of [field]: its [packaged] value when
     *  overridden, else the effective one. */
    fun packagedValue(field: String): String = packaged[field] ?: when (field) {
        "name" -> name
        "comment" -> comment
        "exec" -> exec
        "icon" -> icon
        "terminal" -> terminal.toString()
        else -> ""
    }

    /** A built-in entry with the user's [fields] over its own values. */
    internal fun with(fields: EntryFields, iconPath: String): LauncherEntry = copy(
        name = fields.name ?: name,
        icon = fields.icon.orEmpty(),
        iconFile = fields.iconFile.orEmpty(),
        iconPath = iconPath,
        packaged = mapOf("name" to name, "icon" to ""),
        overridden = fields.toJson().keys().asSequence().toSet() - setOf("hidden", "group"),
        pointer = fields.pointer,
        fullscreen = fields.fullscreen,
        keepScreenOn = fields.keepScreenOn,
        keyboardAtStart = fields.keyboardAtStart,
        keyboardButton = fields.keyboardButton,
    )

    /** The scanned `Terminal=` value. */
    val packagedTerminal: Boolean get() = packagedValue("terminal") == "true"

    /**
     * App-provided entries. Ids carry a `tawc:` prefix no scanned id is
     * allowed to share (the scanner drops them), so hide state and
     * pinned shortcut ids work unchanged.
     */
    enum class Builtin(val id: String, val nameRes: Int, val iconRes: Int, val listed: Boolean = true) {
        /** A window with a shell; its choices count for all terminals. */
        TERM("tawc:term", R.string.builtin_term, R.drawable.ic_terminal),
        /** This distro's processes ([me.phie.tawc.pages.ProcessesPage]). No longer a tile: Running leads there. */
        TASKS("tawc:tasks", R.string.builtin_tasks, R.drawable.ic_task_manager, listed = false),
        /**
         * Runs the distro's upgrade command. No longer a tile (the distro's
         * page has it); kept so earlier pinned shortcuts still work.
         */
        UPDATE("tawc:update", R.string.builtin_update, R.drawable.ic_update, listed = false),
        /**
         * Starts the distro's Syncthing and opens its page
         * ([me.phie.tawc.syncthing.SyncthingActivity]). Offered where
         * Syncthing is installed (notes/syncthing.md).
         */
        SYNCTHING("tawc:syncthing", R.string.builtin_syncthing, R.drawable.ic_syncthing),
        /**
         * This device's Android apps, to turn off, remove and bring back
         * ([me.phie.tawc.debloat.DebloaterActivity], notes/debloater.md). No
         * longer a tile (Settings leads there); pinned ones still work.
         */
        DEBLOATER("tawc:debloater", R.string.builtin_debloater, R.drawable.ic_debloater_app, listed = false);

        /** Runs in a terminal. */
        val opensTerminal: Boolean get() = this == TERM || this == UPDATE

        /** Starts something in the distro, which only tawcroot installs do from here. */
        val tawcrootOnly: Boolean get() = this != TASKS

        /** Can be added to Android's home screen. */
        val pinnable: Boolean get() = this != TASKS

        /** Opens a screen of TAWC's; nothing starts in the distro by that. */
        val opensScreen: Boolean get() = this == TASKS || this == DEBLOATER

        /** Its icon is a full-color logo, not a glyph to tint. */
        val fullColorIcon: Boolean get() = this == SYNCTHING || this == DEBLOATER

        /** Has a form: Syncthing's is a website app but for its address, Terminal's sets how terminals look. */
        val editable: Boolean get() = this == SYNCTHING || this == TERM

        companion object {
            fun fromId(id: String): Builtin? = entries.firstOrNull { it.id == id }
        }
    }

    companion object {
        fun builtin(context: Context, kind: Builtin, hidden: Boolean = false): LauncherEntry =
            LauncherEntry(
                id = kind.id,
                name = context.getString(kind.nameRes),
                comment = "",
                exec = "",
                terminal = kind.opensTerminal,
                iconPath = "",
                source = Source.BUILTIN,
                hidden = hidden,
                builtin = kind,
            )

        /** [kind] as [inst] has it: an [Builtin.editable] one with what the user changed. Blocking. */
        fun builtinIn(context: Context, inst: Installation, kind: Builtin, store: LauncherEntries? = LauncherStore(context).load(inst.id)): LauncherEntry {
            val plain = builtin(context, kind, store?.isHidden(kind.id) == true).copy(group = store?.fields(kind.id)?.group)
            val fields = store?.overrides?.get(kind.id)?.takeIf { kind.editable } ?: return plain
            val launcher = LauncherStore(context)
            val iconPath = fields.iconFile?.let { File(launcher.iconsDir(inst.id), it).path }
                ?: fields.icon?.let { runCatching { NativeBridge.nativeResolveIcon(launcher.rootfs(inst.id).path, it) }.getOrNull() }
            return plain.with(fields, iconPath.orEmpty())
        }

        /** The tiles [inst] offers, with their hide state from [store]. */
        fun builtinsFor(context: Context, inst: Installation, store: LauncherEntries?): List<LauncherEntry> {
            val tawcroot = inst.method == TawcrootMethod.KEY
            val rootfs = LauncherStore(context).rootfs(inst.id)
            val syncthing = tawcroot && me.phie.tawc.syncthing.Syncthing.isInstalled(rootfs)
            return offeredBuiltins(tawcroot, syncthing).map { builtinIn(context, inst, it, store) }
        }

        /** Which tiles a distro offers: those that start something on tawcroot only, Syncthing's where it is installed. */
        fun offeredBuiltins(tawcroot: Boolean, syncthingInstalled: Boolean): List<Builtin> =
            Builtin.entries.filter {
                it.listed && (!it.tawcrootOnly || tawcroot) && (it != Builtin.SYNCTHING || syncthingInstalled)
            }

        /**
         * The Syncthing package's own launchers (start the daemon behind
         * a splash that waits for a window; open the page without logging
         * in) give way to the Syncthing tile wherever it is offered.
         */
        private val SYNCTHING_PACKAGE_LAUNCHERS = setOf("syncthing-start", "syncthing-ui")

        fun withoutSyncthingLaunchers(scanned: List<LauncherEntry>, builtins: List<LauncherEntry>): List<LauncherEntry> =
            if (builtins.none { it.builtin == Builtin.SYNCTHING }) scanned
            else scanned.filterNot { it.id in SYNCTHING_PACKAGE_LAUNCHERS && it.source == Source.DESKTOP }

        /**
         * The store (migrated first, see [LauncherStore.load]) merged
         * into a scan, plus [builtinsFor]: what the apps list shows
         * before filtering. Brings the distro's default apps for files up
         * to date with the scan ([FileDefaults]). Blocking, like [scan].
         */
        fun list(context: Context, inst: Installation): List<LauncherEntry> {
            val launcher = LauncherStore(context)
            val store = launcher.load(inst.id)
            val builtins = builtinsFor(context, inst, store)
            return withBuiltins(withoutSyncthingLaunchers(scanAndSync(launcher.rootfs(inst.id), store), builtins), builtins)
        }

        /** The merged entry [id] of [inst] (built-ins excluded), or null.
         *  Side effects and blocking like [list]. */
        fun find(context: Context, inst: Installation, id: String): LauncherEntry? {
            val launcher = LauncherStore(context)
            val store = launcher.load(inst.id)
            return scanAndSync(launcher.rootfs(inst.id), store).firstOrNull { it.id == id }
        }

        private fun scanAndSync(rootfs: File, store: LauncherEntries?): List<LauncherEntry> {
            // The scanner has no use for groups.
            val entries = scan(rootfs.path).map { e -> store?.fields(e.id)?.group?.let { e.copy(group = it) } ?: e }
            runCatching { FileDefaults.apply(rootfs, entries) }
                .onFailure { Log.w("tawc", "launcher: default apps for files in $rootfs failed", it) }
            return entries
        }

        /** Merge [builtins] into the name-sorted [scanned] list in the
         *  scanner's order (lowercased name, then id). */
        fun withBuiltins(scanned: List<LauncherEntry>, builtins: List<LauncherEntry>): List<LauncherEntry> =
            (scanned + builtins).sortedWith(compareBy<LauncherEntry> { it.name.lowercase() }.thenBy { it.id })

        /**
         * Scan [rootfs] with the Rust scanner (which merges the store
         * beside it) and parse the result. A native failure yields an
         * empty list, same as "no apps". Does not migrate the store:
         * consumers go through [list] or [find]. Blocking file I/O;
         * call on [kotlinx.coroutines.Dispatchers.IO] from UI code.
         */
        fun scan(rootfs: String): List<LauncherEntry> =
            parseList(runCatching { NativeBridge.nativeLauncherScan(rootfs) }.getOrNull())

        /**
         * Hidden-state + search filtering, the pure core of the launcher's
         * list state. [hidden] entries are dropped unless [showHidden]; a
         * search finds them too, after the others, so Enter still starts
         * one that shows. [query] is a case-insensitive substring match
         * against name + id + comment; name-prefix matches sort first (so
         * typing "fire" surfaces Firefox above "WireFire"), everything
         * else keeps the scanner's name order.
         */
        fun filter(
            entries: List<LauncherEntry>,
            showHidden: Boolean,
            query: String,
        ): List<LauncherEntry> {
            val q = query.trim().lowercase()
            val all = if (q.isEmpty()) entries else match(entries, q)
            if (showHidden) return all
            val (hidden, unhidden) = all.partition { it.hidden }
            return if (q.isEmpty()) unhidden else unhidden + hidden
        }

        private fun match(visible: List<LauncherEntry>, q: String): List<LauncherEntry> {
            val prefix = ArrayList<LauncherEntry>()
            val other = ArrayList<LauncherEntry>()
            for (e in visible) {
                val n = e.name.lowercase()
                if (n.startsWith(q)) prefix.add(e)
                else if (n.contains(q) || e.id.lowercase().contains(q) ||
                    e.comment.lowercase().contains(q)) other.add(e)
            }
            return prefix + other
        }

        fun parseList(json: String?): List<LauncherEntry> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(
                            LauncherEntry(
                                id = o.optString("id"),
                                name = o.optString("name"),
                                comment = o.optString("comment"),
                                exec = o.optString("exec"),
                                terminal = o.optBoolean("terminal", false),
                                iconPath = o.optString("iconPath"),
                                path = o.optString("path"),
                                shadows = o.optString("shadows"),
                                icon = o.optString("icon"),
                                iconFile = o.optString("iconFile"),
                                source = if (o.optString("source") == "shortcut") Source.SHORTCUT else Source.DESKTOP,
                                overridden = list(o.optJSONArray("overridden")).toSet(),
                                packaged = strings(o.optJSONObject("packaged")),
                                hidden = o.optBoolean("hidden", false),
                                env = strings(o.optJSONObject("env")),
                                graphics = o.optString("graphics").ifEmpty { null },
                                pointer = o.optString("pointer").ifEmpty { null },
                                fullscreen = o.optString("fullscreen").ifEmpty { null },
                                keepScreenOn = o.opt("keepScreenOn") as? Boolean,
                                keyboardAtStart = o.opt("keyboardAtStart") as? Boolean,
                                zinkGpu = if (o.isNull("zinkGpu")) null else o.optBoolean("zinkGpu"),
                                keyboardButton = o.optString("keyboardButton").ifEmpty { null },
                                browser = o.optBoolean("browser", false),
                                categories = list(o.optJSONArray("categories")),
                                mimeTypes = list(o.optJSONArray("mimeTypes")),
                                web = WebApp.fromJson(o.optJSONObject("web"))?.takeIf { it.url.isNotEmpty() },
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }

        private fun list(a: JSONArray?): List<String> =
            a?.let { (0 until it.length()).map(it::getString) } ?: emptyList()

        /** An object's values as strings (`true`/`false` for booleans). */
        private fun strings(o: JSONObject?): Map<String, String> =
            o?.let { m -> buildMap { for (k in m.keys()) put(k, m.get(k).toString()) } } ?: emptyMap()
    }
}
