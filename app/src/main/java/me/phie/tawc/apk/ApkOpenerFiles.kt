package me.phie.tawc.apk

import android.content.Context
import me.phie.tawc.install.TawcInstall
import me.phie.tawc.install.TawcInstallProvider
import java.io.File

/**
 * Makes "Android Installer" what a distro's programs open Android apps with
 * (notes/apk-install.md "From a distro"): a desktop entry that isn't listed,
 * what it runs where a program doesn't use the session bus, and the file
 * type of the bundles, which Linux doesn't know. [ApkOpener] takes the files.
 */
internal object ApkOpenerFiles : TawcInstallProvider {
    override val name = "android-installer"

    private const val ASSETS = "android-installer"
    private const val ENTRY = "usr/local/share/applications/${ApkOpener.NAME}.desktop"
    private const val MIME = "usr/local/share/mime"
    private const val TYPES = "tawc-android-bundles.xml"

    private val FILES = mapOf(
        "${ApkOpener.NAME}.desktop" to "/$ENTRY",
        "open-apk" to "/usr/lib/tawc/open-apk",
        TYPES to "/$MIME/packages/$TYPES",
    )

    /** What opens them, for [me.phie.tawc.launcher.FileDefaults]; empty without the entry. */
    fun defaults(rootfs: File): Map<String, String> =
        if (!File(rootfs, ENTRY).isFile) emptyMap()
        else listOf("application/vnd.android.package-archive", "application/x-android-app-bundle").associateWith { ApkOpener.NAME }

    override fun entries(context: Context, methodKey: String): List<TawcInstall> = FILES.map { (asset, dest) ->
        val src = asset(context, asset)
        if (asset == "open-apk") src.setExecutable(true, false)
        TawcInstall(src.absolutePath, dest, TawcInstall.Type.COPY)
    }

    private fun asset(context: Context, name: String): File {
        val out = File(context.filesDir, "$ASSETS/$name")
        out.parentFile?.mkdirs()
        context.assets.open("$ASSETS/$name").use { from -> out.outputStream().use(from::copyTo) }
        return out
    }

    /**
     * Programs read the types from this index, made from [TYPES] with
     * update-mime-database. With types of somebody else beside it, theirs
     * is left as it is.
     */
    fun writeMimeCache(context: Context, rootfs: File) {
        val mime = File(rootfs, MIME)
        if (File(mime, "packages").list().orEmpty().any { it != TYPES }) return
        context.assets.open("$ASSETS/mime.cache").use { from -> File(mime, "mime.cache").outputStream().use(from::copyTo) }
    }
}
