package me.phie.tawc.sync

import me.phie.tawc.DeskFullscreen
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.install.Installation
import me.phie.tawc.levels.RunChoices
import org.json.JSONObject

/** What is the same on every device of a distro's own choices for its apps. */
data class DistroSettings(
    val battery: BatterySettings? = null,
    val blurRecents: Boolean? = null,
    val deskFullscreen: DeskFullscreen? = null,
    /** Only its [RunChoices.synced]. */
    val run: RunChoices? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        battery?.let { put("battery", it.toJson()) }
        blurRecents?.let { put("blurRecents", it) }
        deskFullscreen?.let { put("deskFullscreen", it.key) }
        run?.let { put("run", it.toJson()) }
    }

    /** [inst] with these; the rest of [DisplaySettings] stays the device's. */
    fun into(inst: Installation): Installation = inst.copy(
        battery = battery,
        display = (inst.display ?: DisplaySettings())
            .withSynced(DisplaySettings(blurRecents = blurRecents, deskFullscreen = deskFullscreen)).takeUnless { it.isEmpty },
        run = (inst.run ?: RunChoices()).withSynced(run).takeUnless { it.isEmpty },
    )

    companion object {
        fun of(inst: Installation) = DistroSettings(
            inst.battery?.takeUnless { it.isEmpty }, inst.display?.blurRecents, inst.display?.deskFullscreen,
            inst.run?.synced?.takeUnless { it.isEmpty },
        )

        fun fromJson(o: JSONObject?) = DistroSettings(
            BatterySettings.fromJson(o?.optJSONObject("battery")), o?.opt("blurRecents") as? Boolean,
            DeskFullscreen.fromKeyOrNull(o?.opt("deskFullscreen") as? String),
            RunChoices.fromJson(o?.optJSONObject("run"))?.synced?.takeUnless { it.isEmpty },
        )
    }
}

/**
 * [DistroSettings] as one item ([SyncKey.SETTINGS]). Going back to the
 * defaults is a change like any other: the item is then empty, not deleted.
 * Pure.
 */
object SettingsSync {
    class Result(
        val item: SyncItem?,
        val applied: Applied?,
        /** What the distro is to have now. */
        val settings: DistroSettings,
        val changed: Boolean,
        val sent: Boolean,
    )

    /** [editedAt]: when [here] was last written, so what differs in it was changed then at the latest. */
    fun merge(
        here: DistroSettings,
        editedAt: Long,
        item: SyncItem?,
        applied: Applied?,
        remote: SyncItem?,
        device: String,
        now: Long,
    ): Result {
        val text = text(here)
        val hash = Json.hash(text)
        val newest = if (remote != null && remote.newerThan(item)) remote else item
        fun result(item: SyncItem, settings: DistroSettings) = Result(
            item, Applied(version = item.version, hash = Json.hash(text(settings))), settings,
            changed = settings != here, sent = item != newest,
        )
        if (applied?.here != true) {
            // The first time, also for a distro that has synced before without this item:
            // both sides are put together, and what both have set is theirs.
            val theirs = newest?.json() ?: return if (here == DistroSettings()) Result(newest, null, here, changed = false, sent = false)
            else result(SyncItem(SyncItem.stamp(now, newest), device, text), here)
            val both = TileSync.union(theirs, here.toJson())
            val data = Json.canonical(both)
            return result(if (data == newest.data) newest else SyncItem(SyncItem.stamp(now, newest), device, data), DistroSettings.fromJson(both))
        }
        // The same there already: the last pass was cut off, or both were changed alike.
        val changedHere = applied.hash != hash && (newest == null || text(settingsIn(newest)) != text)
        val current = if (!changedHere) newest else {
            val own = SyncItem(SyncItem.stamp(editedAt, item), device, text)
            if (newest != null && newest.newerThan(own)) newest else own
        } ?: return Result(null, applied, here, changed = false, sent = false)
        return if (applied.version == current.version) Result(current, applied, here, changed = false, sent = false)
        else result(current, settingsIn(current))
    }

    private fun settingsIn(item: SyncItem) = DistroSettings.fromJson(item.json())

    private fun text(s: DistroSettings) = Json.canonical(s.toJson())
}
