package me.phie.tawc.launcher

import android.content.Context
import android.content.pm.PackageManager
import me.phie.tawc.AppPaths
import me.phie.tawc.install.RootShell
import me.phie.tawc.install.TawcrootMethod
import java.io.File
import java.io.IOException

/**
 * The Vulkan Graphics choice for Chromium-family apps (Chromium, Chrome,
 * Electron): ANGLE on the GPU's Vulkan through libhybris, composited with
 * Vulkan on X11 (notes/gpu-programs.md). Their bundled Khronos loader is
 * swapped for libhybris's by `libtawc-vkredirect.so`, an LD_AUDIT library.
 */
internal object ChromiumVulkan {
    /** `android.hardware.vulkan.version` 1.1.0, what ANGLE's Vulkan backend needs. */
    private const val VULKAN_1_1 = (1 shl 22) or (1 shl 12)

    private const val ASSET = "libtawc-vkredirect.so"

    /** Where the redirect library is in every rootfs (the shared dir). */
    const val GUEST_AUDIT = "${TawcrootMethod.GUEST_TAWC_SHARE_DIR}/$ASSET"

    /** Same probe as [EntryLauncher.guiCommand]'s `--no-sandbox` one. */
    private const val PAK = "chrome_100_percent.pak"

    private val PATH = listOf("/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin")

    /** Whether Graphics' Default is Vulkan for Chromium-family programs
     *  (1.36.0 had it, 1.37.0 turned it off until X11 programs had the
     *  on-screen keyboard, 1.38.0 turned it back on). */
    const val ON_BY_DEFAULT = true

    fun supported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_1)

    /**
     * Whether [exec]'s program is Chromium-family: its real binary sits
     * next to `chrome_100_percent.pak`, or `/usr/lib/<name>/` holds one
     * (distro wrapper scripts such as Debian's `/usr/bin/chromium`).
     */
    fun isChromiumFamily(rootfs: File, exec: String): Boolean {
        val real = programFile(rootfs, exec) ?: return false
        return File(real.parentFile, PAK).isFile || File(rootfs, "usr/lib/${real.name}/$PAK").isFile
    }

    /** The file [exec]'s program really is, links followed, or null. */
    internal fun programFile(rootfs: File, exec: String): File? {
        val argv0 = EntryLauncher.execArgv0(DesktopEntryFile.splitExec(exec).command) ?: return null
        val candidates = if (argv0.contains('/')) listOf(argv0) else PATH.map { "$it/$argv0" }
        return candidates.firstNotNullOfOrNull { path ->
            RootShell.resolveInRootfs(rootfs, path)?.takeIf { it.isFile }
        }
    }

    /** The library in the shared dir is this APK's: looked at once per process. */
    @Volatile private var current = false

    /** Puts the redirect library in the shared dir, if it isn't there already. */
    fun install(context: Context): Boolean = try {
        val dest = File(AppPaths.from(context).shareDir, ASSET)
        if (!current || !dest.isFile) {
            val abi = android.os.Build.SUPPORTED_ABIS.first()
            val bytes = context.assets.open("vkredirect/$abi/$ASSET").use { it.readBytes() }
            if (!(dest.isFile && dest.readBytes().contentEquals(bytes))) {
                val fresh = File(dest.path + ".new")
                fresh.writeBytes(bytes)
                if (!fresh.renameTo(dest)) throw IOException("cannot write $dest")
            }
            current = true
        }
        true
    } catch (e: IOException) {
        android.util.Log.w("tawc-launcher", "vkredirect: $e")
        false
    }
}
