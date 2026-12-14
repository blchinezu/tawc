package me.phie.tawc.install

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * A distro's timezone follows Android's (notes/installation.md
 * "Timezone"): `/etc/localtime` points at the phone's zone in the
 * rootfs's own zoneinfo, refreshed on every spawn and when Android's
 * zone changes. A zone the user picked is left alone: TAWC replaces the
 * link only when it is missing, points at UTC, or is the one TAWC wrote
 * last ([MARKER]). A regular file there is always the user's.
 */
internal object LinuxTimezone {
    private const val TAG = "tawc"
    private const val ZONEINFO = "/usr/share/zoneinfo/"

    /** Rootfs-relative: the link target TAWC wrote last. */
    const val MARKER = "etc/tawc/localtime"

    private val SAFE_ZONE = Regex("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")

    private val UTC_NAMES = setOf(
        "UTC", "UCT", "Universal", "Zulu", "GMT", "GMT0", "GMT+0", "GMT-0", "Greenwich",
    ).flatMap { listOf(it, "Etc/$it") }.toSet()

    /** [zone] (default: Android's now) into every READY distro, off the main thread. */
    fun applyAll(context: Context, zone: String = TimeZone.getDefault().id) {
        val store = InstallationStore(context.applicationContext)
        thread(name = "tawc-timezone", isDaemon = true) {
            for (inst in store.list()) {
                if (inst.state != Installation.State.READY) continue
                runCatching { apply(store.rootfsDir(inst.id), zone) }
                    .onFailure { Log.w(TAG, "timezone: ${inst.id} failed", it) }
            }
        }
    }

    /**
     * Point [rootfs]'s `/etc/localtime` at [zone] unless the user chose
     * another. [offsetSeconds] (the zone's current UTC offset) picks an
     * `Etc/GMT±N` fallback when the rootfs lacks the zone's file.
     * Returns whether anything was written. Blocking.
     */
    @Synchronized
    fun apply(
        rootfs: File,
        zone: String,
        offsetSeconds: Int = TimeZone.getTimeZone(zone).getOffset(System.currentTimeMillis()) / 1000,
    ): Boolean {
        val etc = File(rootfs, "etc")
        if (!File(rootfs, "usr").isDirectory || !etc.isDirectory) return false
        val link = File(etc, "localtime").toPath()
        val current: String? = when {
            !Files.exists(link, LinkOption.NOFOLLOW_LINKS) -> null
            Files.isSymbolicLink(link) -> Files.readSymbolicLink(link).toString()
            else -> return false
        }
        val marker = File(rootfs, MARKER)
        val last = runCatching { marker.readText().trim() }.getOrNull()
        val target = targetFor(rootfs, zone, offsetSeconds) ?: return false
        // Already Android's zone: adopted, so it follows from now on.
        if (current != null && current != last && current != target && !isUtc(current)) return false
        if (current != target) {
            val tmp = File(etc, ".localtime.tawc-new").toPath()
            Files.deleteIfExists(tmp)
            Files.createSymbolicLink(tmp, Paths.get(target))
            Files.move(tmp, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // Debian's older tools read the name from here; only kept up
            // where the distro has one.
            val timezone = File(etc, "timezone")
            if (timezone.isFile && !Files.isSymbolicLink(timezone.toPath())) {
                timezone.writeText(target.removePrefix(ZONEINFO) + "\n")
            }
        }
        if (last != target) {
            marker.parentFile?.mkdirs()
            marker.writeText(target + "\n")
        }
        return current != target || last != target
    }

    /** The link target for [zone]: its zoneinfo file, else a whole-hour fixed offset, else null. */
    fun targetFor(rootfs: File, zone: String, offsetSeconds: Int): String? {
        if (zone.matches(SAFE_ZONE) && exists(rootfs, ZONEINFO + zone)) return ZONEINFO + zone
        if (offsetSeconds % 3600 != 0) return null
        val hours = offsetSeconds / 3600
        // POSIX signs: Etc/GMT-2 is two hours ahead of UTC.
        val name = if (hours == 0) "Etc/UTC" else "Etc/GMT${if (hours > 0) "-" else "+"}${abs(hours)}"
        return (ZONEINFO + name).takeIf { exists(rootfs, it) }
    }

    /** A link target naming UTC, in any of tzdata's spellings. */
    fun isUtc(target: String): Boolean = target.substringAfterLast("zoneinfo/") in UTC_NAMES

    private fun exists(rootfs: File, guestPath: String): Boolean =
        Files.exists(File(rootfs, guestPath.removePrefix("/")).toPath(), LinkOption.NOFOLLOW_LINKS)
}
