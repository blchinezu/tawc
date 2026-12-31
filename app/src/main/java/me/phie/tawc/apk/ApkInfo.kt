package me.phie.tawc.apk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.DisplayMetrics
import java.io.File

/** What an APK is, and how it stands to what is installed under its name. */
internal class ApkInfo(
    val pkg: String,
    val label: String,
    val icon: Drawable?,
    val version: String,
    val code: Long,
    /** Null: a new app. */
    val old: Old?,
) {
    class Old(
        val version: String,
        val code: Long,
        /** Came with the device: it can't be uninstalled to make room. */
        val system: Boolean,
        /** False: somebody else signed the new one. Null: Android doesn't tell. */
        val sameSigner: Boolean?,
    )

    val older: Boolean get() = old != null && code < old.code

    /** Android doesn't install it over the old one. */
    val blocked: Boolean get() = older || old?.sameSigner == false

    companion object {
        /** Null when Android can't read [base]. */
        fun read(context: Context, base: File): ApkInfo? {
            val pm = context.packageManager
            val info = pm.getPackageArchiveInfo(base.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return null
            val app = info.applicationInfo?.apply {
                // Its name and icon are read from there.
                sourceDir = base.path
                publicSourceDir = base.path
            }
            return ApkInfo(
                pkg = info.packageName,
                label = app?.loadLabel(pm)?.toString()?.ifBlank { null } ?: info.packageName,
                icon = runCatching { app?.loadIcon(pm) }.getOrNull(),
                version = versionOf(info),
                code = info.longVersionCode,
                old = installed(context, info.packageName)?.let { old ->
                    Old(
                        versionOf(old), old.longVersionCode,
                        (old.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0,
                        sameSigner(pm, signers(pm, base, info), old),
                    )
                },
            )
        }

        private fun versionOf(info: PackageInfo) = info.versionName?.ifBlank { null } ?: info.longVersionCode.toString()

        private fun installed(context: Context, pkg: String): PackageInfo? = try {
            context.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

        /** Earlier keys too, where the app changed its key and says so. */
        private fun signers(pm: PackageManager, base: File, info: PackageInfo): List<Signature> {
            info.signingInfo?.let { s -> (if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory)?.let { return it.toList() } }
            // Some Androids leave that out for files.
            @Suppress("DEPRECATION")
            return pm.getPackageArchiveInfo(base.path, PackageManager.GET_SIGNATURES)?.signatures.orEmpty().toList()
        }

        private fun sameSigner(pm: PackageManager, new: List<Signature>, old: PackageInfo): Boolean? {
            val had = old.signingInfo?.apkContentsSigners.orEmpty()
            if (new.isEmpty() || had.isEmpty()) return null
            return had.any { it in new } ||
                new.any { pm.hasSigningCertificate(old.packageName, it.toByteArray(), PackageManager.CERT_INPUT_RAW_X509) }
        }

        fun device(context: Context): DeviceTraits {
            val locales = context.resources.configuration.locales
            val languages = (0 until locales.size()).mapTo(hashSetOf("en")) { locales[it].language }
            // Java's old names for them and today's.
            for ((a, b) in listOf("iw" to "he", "in" to "id", "ji" to "yi", "tl" to "fil")) {
                if (a in languages) languages += b
                if (b in languages) languages += a
            }
            return DeviceTraits(Build.SUPPORTED_ABIS.toList(), DisplayMetrics.DENSITY_DEVICE_STABLE, languages)
        }
    }
}
