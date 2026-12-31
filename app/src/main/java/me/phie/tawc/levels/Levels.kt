package me.phie.tawc.levels

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.Settings
import me.phie.tawc.battery.AppPower
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.compositor.MouseWatcher
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.ChromiumVulkan
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.sync.SyncEngine
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Where a setting can be made. */
sealed interface Level {
    /** The distro it is in, or null. */
    val distro: String? get() = null

    data object Everywhere : Level
    data class Distro(override val distro: String) : Level
    data class Tile(override val distro: String, val entry: String) : Level
}

/** One step of a [Chain]. */
class Layer(
    /** Where its settings are made; null: they are TAWC's own for that kind of program. */
    val level: Level?,
    val what: What,
    /** A distro's or tile's. */
    val name: String,
    val choices: Choices,
) {
    enum class What { EVERYWHERE, DISTRO, CHROMIUM, TERMINALS, BROWSER, TERMINAL, WEBSITES, TILE }
}

/**
 * The levels above [level] and itself, from the weakest to the strongest: all
 * of TAWC, the distro, a website's browser or the Terminal tile of what runs
 * in a terminal, the tile. Between them what TAWC does with some kinds of
 * programs unless told otherwise. Pure.
 */
class Chain(val level: Level, val layers: List<Layer>, val kind: TileKind? = null, val isBrowser: Boolean = false) {
    val own: Layer get() = layers.last()

    /** Set at this level itself. The app-wide level has a value for everything, so there it is no matter. */
    fun isOwn(setting: RunSetting<*>): Boolean = setting.get(own.choices) != null

    /** The layer that decides [setting]; null: its default does. [above]: without this level. */
    fun from(setting: RunSetting<*>, above: Boolean = false): Layer? =
        (if (above) layers.dropLast(1) else layers).lastOrNull { setting.get(it.choices) != null }

    fun <T : Any> value(setting: RunSetting<T>, above: Boolean = false): T =
        from(setting, above)?.let { setting.get(it.choices) } ?: setting.default
}

/** Reads and writes [Choices] at every [Level] (notes/levels.md). */
object Levels {
    private const val TAG = "tawc"

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-levels").apply { isDaemon = true } }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val mutableChanged = MutableStateFlow(0)

    /** Counts changes made here, for the pages that show them. */
    val changed: StateFlow<Int> get() = mutableChanged

    private val websites = Choices(run = RunChoices(pointer = WebApp.POINTER))
    private val terminals = Choices(battery = BatterySettings.TERMINAL)
    private val chromium = Choices(run = RunChoices(graphics = GraphicsChoice.Vulkan))

    // ---- for windows and launches ---------------------------------------

    /** [RunChoices] of the windows of a tile. No touch or pen: the app-wide one ([Settings]). Reads files. */
    fun runOf(context: Context, installId: String, entryId: String): RunChoices {
        val inst = InstallationStore(context).load(installId) ?: return RunChoices()
        val launcher = LauncherStore(context)
        val fields = launcher.fields(installId, entryId)
        val site = fields?.web != null || me.phie.tawc.syncthing.SyncthingPage.installOf(installId, entryId) != null
        val followed = WebApps.followed(context, inst, entryId)?.takeIf { it != LauncherEntry.Builtin.TERM.id }
        return RunChoices.merge(
            RunChoices.of(fields), websites.run.takeIf { site }, followed?.let { RunChoices.of(launcher.fields(installId, it)) }, inst.run,
            Settings.everywhere.run,
        )
    }

    /** The same for a start of [entry], from what is loaded already, with what counts everywhere.
     *  [browser]: what the website [entry] opens in. Touch isn't filled in: the compositor has that. */
    fun forLaunch(
        inst: Installation?, entry: LauncherEntry, browser: LauncherEntry? = null, everywhere: RunChoices? = Settings.everywhere.run,
    ): RunChoices = RunChoices.merge(of(entry), websites.run.takeIf { entry.web != null }, browser?.let(::of), inst?.run, everywhere)

    private fun of(entry: LauncherEntry) = RunChoices(
        graphics = GraphicsChoice.fromKeyOrNull(entry.graphics),
        pointer = me.phie.tawc.PointerEmulation.fromKeyOrNull(entry.pointer),
        fullscreen = me.phie.tawc.launcher.StartFullscreen.fromKeyOrNull(entry.fullscreen),
        keepScreenOn = entry.keepScreenOn,
        keyboardAtStart = entry.keyboardAtStart,
    )

    /** The graphics driver of the distro in [rootfs], for programs without one of their own. */
    fun driverOf(rootfs: String): GraphicsBackend {
        val text = runCatching { File(File(rootfs).parentFile, InstallationStore.METADATA).readText() }.getOrNull()
        val run = text?.let { runCatching { RunChoices.fromJson(JSONObject(it).optJSONObject("run")) }.getOrNull() }
        return driverOf(run)
    }

    fun driverOf(run: RunChoices?): GraphicsBackend = (run?.graphics as? GraphicsChoice.Backend)?.backend ?: Settings.graphicsBackend

    // ---- for the pages --------------------------------------------------

    /** Null when the distro is gone. */
    suspend fun load(context: Context, level: Level): Chain? = withContext(dispatcher) {
        runCatching { chain(context.applicationContext, level) }
            .onFailure { Log.w(TAG, "levels: $level: $it") }.getOrNull()
    }

    private fun chain(context: Context, level: Level): Chain? {
        val layers = ArrayList<Layer>()
        layers += Layer(Level.Everywhere, Layer.What.EVERYWHERE, "", Choices.everywhere())
        val distro = level.distro ?: return Chain(level, layers)
        val inst = InstallationStore(context).load(distro) ?: return null
        layers += Layer(Level.Distro(distro), Layer.What.DISTRO, DistroRegistry.displayLabel(inst), Choices.of(inst))
        val id = (level as? Level.Tile)?.entry ?: return Chain(level, layers)
        val launcher = LauncherStore(context)
        val store = launcher.load(distro)
        val all = LauncherEntry.list(context, inst)
        val entry = all.firstOrNull { it.id == id }
        val kind = kindOf(inst, entry)
        val followed = WebApps.followed(context, inst, id, running = false)
        fun name(tile: String) = all.firstOrNull { it.id == tile }?.name.orEmpty().ifEmpty { tile }
        when (kind) {
            TileKind.TERMINAL -> {
                layers += Layer(null, Layer.What.TERMINALS, "", terminals)
                if (followed != null) {
                    layers += Layer(Level.Tile(distro, followed), Layer.What.TERMINAL, name(followed), Choices.of(store?.fields(followed), terminal = true))
                }
            }
            TileKind.WEBSITE -> {
                if (followed != null) {
                    layers += Layer(Level.Tile(distro, followed), Layer.What.BROWSER, name(followed), Choices.of(store?.fields(followed), terminal = false))
                }
                layers += Layer(null, Layer.What.WEBSITES, "", websites)
            }
            TileKind.PROGRAM -> if (isChromium(launcher, distro, entry) && ChromiumVulkan.ON_BY_DEFAULT && ChromiumVulkan.supported(context)) {
                layers += Layer(null, Layer.What.CHROMIUM, "", chromium)
            }
        }
        val isChromium = kind == TileKind.PROGRAM && isChromium(launcher, distro, entry)
        layers += Layer(
            level, Layer.What.TILE, name(id),
            Choices.of(store?.fields(id), kind == TileKind.TERMINAL, isChromium, driverOf(inst.run)),
        )
        return Chain(level, layers, kind, isBrowser = entry?.browser == true && entry.web == null)
    }

    fun kindOf(inst: Installation, entry: LauncherEntry?): TileKind = when {
        entry == null -> TileKind.PROGRAM
        entry.web != null || entry.builtin == LauncherEntry.Builtin.SYNCTHING -> TileKind.WEBSITE
        entry.builtin == LauncherEntry.Builtin.TERM || (entry.terminal && inst.method == TawcrootMethod.KEY) -> TileKind.TERMINAL
        else -> TileKind.PROGRAM
    }

    private fun isChromium(launcher: LauncherStore, distro: String, entry: LauncherEntry?): Boolean =
        entry != null && entry.builtin == null && !entry.terminal &&
            runCatching { ChromiumVulkan.isChromiumFamily(launcher.rootfs(distro), entry.exec) }.getOrDefault(false)

    /** What the levels below [level] set themselves, which is what a change here doesn't reach. */
    suspend fun below(context: Context, level: Level, show: (Installation) -> Boolean): List<Layer> = withContext(dispatcher) {
        if (level is Level.Tile) return@withContext emptyList()
        runCatching {
            val app = context.applicationContext
            val launcher = LauncherStore(app)
            InstallationStore(app).list()
                .filter { it.state == Installation.State.READY && (level.distro == null || level.distro == it.id) }
                .flatMap { inst ->
                    val found = ArrayList<Layer>()
                    val own = Choices.of(inst)
                    if (level == Level.Everywhere && own != Choices()) {
                        found += Layer(Level.Distro(inst.id), Layer.What.DISTRO, DistroRegistry.displayLabel(inst), own)
                    }
                    // A locked distro doesn't tell what is in it.
                    if (show(inst)) found += tiles(app, launcher, inst)
                    found
                }
        }.onFailure { Log.w(TAG, "levels below $level: $it") }.getOrDefault(emptyList())
    }

    private fun tiles(context: Context, launcher: LauncherStore, inst: Installation): List<Layer> {
        val store = launcher.load(inst.id) ?: return emptyList()
        val stored = store.overrides + store.shortcuts
        if (stored.none { (_, f) -> hasChoices(f) }) return emptyList()
        return LauncherEntry.list(context, inst).mapNotNull { e ->
            val fields = stored[e.id]?.takeIf(::hasChoices) ?: return@mapNotNull null
            val choices = Choices.of(fields, kindOf(inst, e) == TileKind.TERMINAL)
            Layer(Level.Tile(inst.id, e.id), Layer.What.TILE, e.name.ifEmpty { e.id }, choices)
        }
    }

    private fun hasChoices(f: me.phie.tawc.launcher.EntryFields) = Choices.of(f, f.term != null) != Choices()

    /** Sets [setting] at [level]; null: as the level above has it. Reads what is there first, so that
     *  nothing else changes. [done] hears on the main thread whether it was saved. */
    fun <T : Any> set(context: Context, level: Level, kind: TileKind?, setting: RunSetting<T>, value: T?, done: (Boolean) -> Unit = {}) =
        change(context, level, kind, done) { setting.with(it, value) }

    fun change(context: Context, level: Level, kind: TileKind?, done: (Boolean) -> Unit = {}, change: (Choices) -> Choices) {
        val app = context.applicationContext
        // Not in a page's scope: it may close right after a pick.
        scope.launch {
            val ok = runCatching { store(app, level, kind, change) }.onFailure { Log.w(TAG, "levels: $level: $it") }.getOrDefault(false)
            applied(level)
            withContext(kotlinx.coroutines.Dispatchers.Main) { done(ok) }
        }
    }

    private fun store(context: Context, level: Level, kind: TileKind?, change: (Choices) -> Choices): Boolean = when (level) {
        Level.Everywhere -> {
            Choices.saveEverywhere(change(Choices.everywhere()))
            true
        }
        is Level.Distro -> InstallationStore(context).update(level.distro) { inst ->
            val steady = inst.state == Installation.State.READY || inst.state == Installation.State.FAILED
            if (steady) change(Choices.of(inst)).into(inst) else null
        } != null
        is Level.Tile -> {
            val terminal = kind == TileKind.TERMINAL
            val launcher = LauncherStore(context)
            // Only the old GPU checkbox needs to know.
            val inst = if (launcher.fields(level.distro, level.entry)?.zinkGpu == null) null else InstallationStore(context).load(level.distro)
            val chromium = inst != null && isChromium(launcher, inst.id, LauncherEntry.find(context, inst, level.entry))
            val driver = driverOf(inst?.run)
            launcher.update(level.distro) { s, _ ->
                val shortcut = s.shortcuts[level.entry]
                val old = shortcut ?: s.overrides[level.entry] ?: me.phie.tawc.launcher.EntryFields()
                val new = change(Choices.of(old, terminal, chromium, driver)).into(old, terminal)
                if (shortcut != null) s.withShortcut(level.entry, new) else s.withOverride(level.entry, new)
            } != null
        }
    }

    /** Open windows and whatever else follows these settings. */
    private fun applied(level: Level) {
        AppPower.settingsChanged()
        if (level == Level.Everywhere) {
            NativeBridge.nativeSetPointerEmulation(Settings.pointerEmulation.ordinal)
            NativeBridge.nativeSetOutputScale(Settings.outputScale)
            android.os.Handler(android.os.Looper.getMainLooper()).post { MouseWatcher.refresh() }
        }
        // A tile's are in LauncherStore, which is followed by itself.
        if (level !is Level.Tile) WindowScale.changes.update { it + 1 }
        if (level is Level.Distro) SyncEngine.kick()
        mutableChanged.update { it + 1 }
    }
}
