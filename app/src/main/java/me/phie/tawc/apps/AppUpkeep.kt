package me.phie.tawc.apps

import android.content.Context
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.UserRootfsSession
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.tasks.GuestServices
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Gives apps installed by an older TAWC what their install scripts
 * add today (`assets/apps/upkeep.sh`, notes/app-installer.md
 * "Upkeep"). Decided by what is in the rootfs, never by version, and
 * tried again on the next start of TAWC if it fails.
 *
 * Runs behind a program the user started: the distro is open then
 * (its lock, its ZeroTier networks), and nothing starts by itself.
 */
internal object AppUpkeep {
    private const val TAG = "tawc"

    /** Rootfs-relative, all written by upkeep.sh: left by a run that was cut off... */
    const val RUNNING_FILE = "etc/tawc/upkeep-running"

    /** ...and the browsers' codecs and libnotify were set up once (removing them is the user's choice). */
    const val CODECS_FILE = "etc/tawc/browser-codecs"
    const val NOTIFICATIONS_FILE = "etc/tawc/browser-notifications"

    /** Out of the way of the program that is just starting. */
    private const val DELAY_MS = 20_000L

    private val BROWSERS = listOf("opt/zen", "usr/lib/firefox", "usr/lib/firefox-esr")

    /** Arch's own firefox depends on ffmpeg. */
    private val ARCH_NEED_CODECS = listOf("opt/zen")

    private val AVCODEC = Regex("""libavcodec\.so\.\d+""")
    private val LIBNOTIFY = Regex("""libnotify\.so\.\d+""")

    /** Distros tried since TAWC started. */
    private val tried = ConcurrentHashMap.newKeySet<String>()

    /** Whether [rootfs] lacks something upkeep.sh would add. A few file checks. */
    fun needed(rootfs: File, family: String): Boolean =
        thumbnailsNeeded(rootfs) || audacityWrapperOld(rootfs) || packagesNeeded(rootfs, family)

    /** Files from before its thumbnail wrapper (`nautilus/thumbnails.sh`). */
    private fun thumbnailsNeeded(rootfs: File): Boolean =
        exists(File(rootfs, "usr/bin/nautilus")) && !exists(File(rootfs, "usr/local/bin/nautilus"))

    /** The wrapper of 1.60.5 and older drew Audacity in software, without waveforms (`audacity/wrapper.sh`). */
    private fun audacityWrapperOld(rootfs: File): Boolean {
        val wrapper = File(rootfs, "usr/local/bin/audacity")
        return exists(File(rootfs, "usr/bin/audacity")) &&
            Files.isRegularFile(wrapper.toPath(), LinkOption.NOFOLLOW_LINKS) && wrapper.length() < 4096 &&
            runCatching { "render Qt Quick in software" in wrapper.readText() }.getOrDefault(false)
    }

    /** The part that needs the package manager and the network. */
    fun packagesNeeded(rootfs: File, family: String): Boolean {
        if (exists(File(rootfs, RUNNING_FILE))) return true
        val browsers = BROWSERS.filter { exists(File(rootfs, "$it/libxul.so")) }
        if (browsers.isEmpty()) return false
        val needCodecs = if (family == "arch") browsers.filter { it in ARCH_NEED_CODECS } else browsers
        return (needCodecs.isNotEmpty() && !exists(File(rootfs, CODECS_FILE)) && !hasLib(rootfs, AVCODEC)) ||
            (!exists(File(rootfs, NOTIFICATIONS_FILE)) && !hasLib(rootfs, LIBNOTIFY))
    }

    private fun hasLib(rootfs: File, name: Regex): Boolean {
        val lib = File(rootfs, "usr/lib")
        val dirs = listOf(lib) + lib.listFiles { f -> f.name.endsWith("-linux-gnu") }.orEmpty()
        return dirs.any { d -> d.list().orEmpty().any { name.matches(it) } }
    }

    /** [program] was just started in [installId]: see to its distro in the background if needed. */
    fun afterLaunch(context: Context, installId: String, method: InstallationMethod, rootfs: String, program: Process) {
        val family = InstallationStore(context).load(installId)?.let { DistroRegistry.forKey(it.distro) }?.appFamily ?: return
        if (installId in tried || !needed(File(rootfs), family) || !tried.add(installId)) return
        // The process dies with the thread that started it, so this one stays.
        thread(name = "tawc-upkeep", isDaemon = true) {
            try {
                Thread.sleep(DELAY_MS)
                if (!program.isAlive) {
                    tried -= installId
                    return@thread
                }
                run(context, method, rootfs, family)
            } catch (t: Throwable) {
                Log.w(TAG, "upkeep of $installId failed", t)
            }
        }
    }

    private fun run(context: Context, method: InstallationMethod, rootfs: String, family: String) {
        AppCatalog.syncGuestFiles(context)
        val what = if (packagesNeeded(File(rootfs), family)) "packages" else "files"
        val proc = UserRootfsSession.startInside(
            context, method, rootfs, "bash ${AppCatalog.GUEST_DIR}/upkeep.sh $family $what </dev/null 2>&1",
            label = context.getString(R.string.upkeep_label),
        )
        // TAWC's own work, not a program that keeps the distro open.
        val pid = MethodRunHelper.pidOf(proc)
        GuestServices.add(pid)
        try {
            val r = MethodRunHelper.collectProcess(proc, onLine = null)
            if (r.exitCode == 0) Log.i(TAG, "upkeep: done")
            else Log.w(TAG, "upkeep: exit ${r.exitCode}: ${r.output.takeLast(600)}")
        } finally {
            GuestServices.remove(pid)
        }
    }

    private fun exists(f: File): Boolean = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)
}
