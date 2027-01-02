package me.phie.tawc.sync

import me.phie.tawc.folders.FolderStore
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.zerotier.ZtNetwork
import java.io.File

/**
 * One look of a distro at its share: brings its tiles, its settings and what
 * TAWC remembers up to date, says what else is to be done (networks, apps), and
 * writes this device's file. No Android in here. See notes/sync.md.
 */
class SyncPass(
    private val id: String,
    private val config: SyncConfig,
    private val files: SyncFiles,
    private val folder: SyncFolder,
    private val launcher: LauncherStore,
    /** What the user calls the device. */
    private val deviceName: String,
    /** `Distro.key`. */
    private val distro: String,
    private val now: Long,
    /** Those linked to the distro; null: not now. */
    private val networks: List<ZtNetwork>?,
    private val settings: SettingsStore,
    /** The one of [folder]. */
    private val passphrase: Passphrase,
    private val passwordRounds: Int = PasswordBox.ROUNDS,
    private val lock: LockStore = LockStore { it },
    private val folders: FolderStore,
    /** Null: the packages can't be looked at now. */
    private val inventory: (known: Set<String>, logs: Map<String, String>) -> Inventory?,
) {
    fun interface SettingsStore {
        /** Stores what [change] makes of the distro's settings, under their lock; [at] is when they were
         *  last written. Doesn't call it when they can't be changed now. */
        fun edit(change: (here: DistroSettings, at: Long) -> DistroSettings)
    }

    fun interface LockStore {
        /** The device's lock password ([SyncKey.LOCK]) becomes [theirs] if that is newer; returns what it is now. */
        fun newest(theirs: SyncItem?): SyncItem?
    }

    class Result(
        val state: SyncState,
        /** The first sync with this folder. */
        val joining: Boolean,
        val tiles: TileSync.Result?,
        /** The groups the tiles are in. */
        val groups: GroupSync.Result?,
        /** The networks the distro is to have instead of what it has. */
        val networks: List<ZtNetwork>?,
        val apps: AppSync.Result?,
        val settings: SettingsSync.Result?,
        /** Something went out from here, for the question before the first sync. */
        val networksSent: Boolean,
        /** Names of the other devices in the folder. */
        val devices: List<String>,
        /** A device has a TAWC whose file this one can't read. */
        val tooNew: Boolean,
        /** A tile's icon hasn't arrived yet. */
        val iconsMissing: Boolean,
        /** [SyncFolder.Contents.shut]. */
        val shut: Set<String>,
        /** The remote folders; [FolderSync.Result.wanted] is still to be done. */
        val folders: FolderSync.Result?,
        /** How the passwords of SSH tiles stand; null: not looked at. */
        val passwords: PasswordSync.Result?,
    )

    /** [dry]: only what would happen; nothing is written. */
    fun run(dry: Boolean = false): Result {
        val contents = folder.read()
        val remote = DeviceFile.merge(contents.files)
        val old = files.state(launcher.file(id))
        val joining = old == null || old.place != config.place
        var state = if (joining) SyncState(config.place) else old!!

        var tiles: TileSync.Result? = null
        var groups: GroupSync.Result? = null
        launcher.edit(id) { store ->
            // The store is gone: nobody deleted those tiles one by one.
            val lost = store.editedAt == null && state.applied.any { (k, a) -> a.here && (TileSync.handles(k) || GroupSync.handles(k)) }
            val g = GroupSync(config.device, now, store.editedAt ?: now, joining || lost)
                .merge(store.entries, state.items, if (lost) emptyMap() else state.applied, remote)
            groups = g
            val r = TileSync(
                config.device, now, store.editedAt ?: now, joining || lost,
                iconHash = { name -> hashOf(store.icon(name)) },
                takeIcon = { hash, slug -> if (dry) null else folder.icon(hash)?.let { store.addIcon(it, slug) } },
            ).merge(g.store, state.items, if (lost) emptyMap() else state.applied, remote)
            tiles = r
            state = state.copy(
                items = state.items.filterKeys { !TileSync.handles(it) && !GroupSync.handles(it) } + r.items + g.items,
                applied = state.applied.filterKeys { !TileSync.handles(it) && !GroupSync.handles(it) } + r.applied + g.applied,
            )
            if (dry) return@edit
            // The share may have lost one: every device puts back what it has.
            val wanted = TileSync.icons(r.items)
            // That is a change of its own, which the next look sends.
            val next = r.store.regrouped(g.moved)
            for (name in next.referencedIcons()) {
                val hash = hashOf(store.icon(name)) ?: continue
                if (hash in wanted) folder.putIcon(hash) { store.icon(name).readBytes() }
            }
            if (next != store.entries) {
                files.ahead(state, next.toJson())
                store.write(next)
            }
        }

        val passwords = if (dry) null else passwords(state, remote)
        passwords?.let { r ->
            state = state.copy(
                items = state.items.filterKeys { !PasswordSync.handles(it) } + r.items,
                applied = state.applied.filterKeys { !PasswordSync.handles(it) } + r.applied,
            )
        }

        val tileKeys = state.applied.mapNotNull { (k, a) -> a.localId?.takeIf { k.startsWith(SyncKey.TILE) }?.let { it to k } }.toMap()
        val folderSync = FolderSync(config.device, now, folders.editedAt(id).takeIf { it > 0 } ?: now, joining, tileKeys)
            .merge(folders.load(id), state.items, state.applied, remote)
        state = state.copy(
            items = state.items.filterKeys { !FolderSync.handles(it) } + folderSync.items,
            applied = state.applied.filterKeys { !FolderSync.handles(it) } + folderSync.applied,
        )

        val lockNow = listOfNotNull(state.items[SyncKey.LOCK], remote[SyncKey.LOCK]).maxByOrNull { it.version }.let { if (dry) it else lock.newest(it) }
        if (lockNow != null) state = state.copy(items = state.items + (SyncKey.LOCK to lockNow))

        // Cut off after this, the next look finds the same here as there.
        var changed: SettingsSync.Result? = null
        settings.edit { here, at ->
            val key = SyncKey.SETTINGS
            val r = SettingsSync.merge(here, at, state.items[key], state.applied[key], remote[key], config.device, now)
            changed = r
            r.item?.let { state = state.copy(items = state.items + (key to it)) }
            r.applied?.let { state = state.copy(applied = state.applied + (key to it)) }
            if (dry) here else r.settings
        }

        var wantedNetworks: List<ZtNetwork>? = null
        var networksSent = false
        if (networks != null) {
            val key = SyncKey.ZEROTIER
            val r = ZtSync.merge(networks, state.items[key], state.applied[key], remote[key], config.device, now, joining)
            r.item?.let { state = state.copy(items = state.items + (key to it)) }
            r.applied?.let { state = state.copy(applied = state.applied + (key to it)) }
            wantedNetworks = r.wanted
            networksSent = r.sent
        }

        var apps: AppSync.Result? = null
        val inv = inventory(state.items.keys + state.applied.keys + remote.keys, state.logs)
        if (inv != null) {
            val r = AppSync(config.device, now, joining, distro).merge(inv.here, inv::asked, state.items, state.applied, remote)
            apps = r
            state = state.copy(
                items = state.items.filterKeys { !SyncKey.isInstallable(it, distro) } + r.items,
                applied = state.applied.filterKeys { !SyncKey.isInstallable(it, distro) } + r.applied,
                logs = inv.logs,
                along = state.along.filterKeys { k -> r.jobs.any { it.key == k } },
            )
        }

        // What this distro has no use for, and kinds of a newer TAWC: passed on.
        val rest = remote.filter { (k, item) ->
            !TileSync.handles(k) && !GroupSync.handles(k) && !PasswordSync.handles(k) && !FolderSync.handles(k) && k != SyncKey.ZEROTIER && k != SyncKey.SETTINGS && k != SyncKey.LOCK && !SyncKey.isInstallable(k, distro) && item.newerThan(state.items[k])
        }
        if (rest.isNotEmpty()) state = state.copy(items = state.items + rest)

        if (!dry) {
            if (state != old) files.save(state)
            folder.write(DeviceFile(config.device, deviceName, distro, state.items))
            folder.dropPlain(state.items)
            // Whoever can't be read may still use an icon.
            if (!contents.tooNew && contents.shut.isEmpty()) folder.dropIcons(TileSync.icons(state.items) + contents.files.flatMap { TileSync.icons(it.items) }, now)
        }
        return Result(
            state = state,
            joining = joining,
            tiles = tiles,
            groups = groups,
            networks = wantedNetworks,
            apps = apps,
            settings = changed,
            networksSent = networksSent,
            devices = contents.files.filter { it.device != config.device }.distinctBy { it.device }.map { it.name }.sorted(),
            tooNew = contents.tooNew,
            shut = contents.shut,
            iconsMissing = state.applied.values.any { it.waitsForIcon != null },
            passwords = passwords,
            folders = folderSync,
        )
    }

    private fun passwords(state: SyncState, remote: Map<String, SyncItem>): PasswordSync.Result? {
        val tiles = launcher.load(id)?.shortcuts?.filterValues { it.ssh != null }?.keys ?: return null
        val sync = PasswordSync(config.device, now, passphrase, passwordRounds)
        if (tiles.isEmpty()) return sync.merge(emptyMap(), 0, tiles, state.items, state.applied, remote)
        var result: PasswordSync.Result? = null
        launcher.passwords(id).edit { here, at ->
            sync.merge(here, at, tiles, state.items, state.applied, remote).also { result = it }.here
        }
        return result
    }

    private class Hashed(val stamp: String, val hash: String)

    private companion object {
        val hashes = java.util.concurrent.ConcurrentHashMap<String, Hashed>()

        fun hashOf(f: File): String? {
            val stamp = "${f.lastModified()} ${f.length()}"
            hashes[f.path]?.takeIf { it.stamp == stamp }?.let { return it.hash }
            val hash = runCatching { Json.hash(f.readBytes()) }.getOrNull() ?: return null
            hashes[f.path] = Hashed(stamp, hash)
            return hash
        }
    }
}
