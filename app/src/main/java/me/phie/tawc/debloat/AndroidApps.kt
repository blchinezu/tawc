package me.phie.tawc.debloat

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings

/** Reads the device's apps from Android; needs no debugging. Blocking. */
class AndroidApps(private val context: Context, private val ratings: Map<String, DebloatList.Entry>) {
    private val pm = context.packageManager
    private val home = pm.resolveActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
    )?.activityInfo?.packageName
    private val keyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        ?.substringBefore('/')
    private val settings = pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.packageName

    /** Every app, by name. */
    fun all(): List<AndroidApp> = pm.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        .mapNotNull(::read)
        .sortedWith(ORDER)

    /** [pkg] as it is now, or null when it is gone for good. */
    fun one(pkg: String): AndroidApp? =
        runCatching { pm.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES) }.getOrNull()?.let(::read)

    private fun read(info: PackageInfo): AndroidApp? {
        val app = info.applicationInfo ?: return null
        val system = app.flags and ApplicationInfo.FLAG_SYSTEM != 0
        val installed = app.flags and ApplicationInfo.FLAG_INSTALLED != 0
        // Only kept data, or another user's: nothing to restore from here.
        if (!installed && !system) return null
        val rated = ratings[info.packageName]
        return AndroidApp(
            pkg = info.packageName,
            label = label(app),
            system = system,
            state = when {
                !installed -> AndroidApp.State.REMOVED
                !app.enabled -> AndroidApp.State.DISABLED
                else -> AndroidApp.State.ON
            },
            version = info.versionName.orEmpty(),
            rating = rated?.rating ?: AndroidApp.Rating.UNKNOWN,
            description = rated?.description.orEmpty(),
            neededBy = rated?.neededBy.orEmpty(),
            kept = when (info.packageName) {
                context.packageName -> AndroidApp.Kept.TAWC
                "android", "com.android.systemui", SHELL, settings -> AndroidApp.Kept.ANDROID
                home -> AndroidApp.Kept.HOME
                keyboard -> AndroidApp.Kept.KEYBOARD
                else -> null
            },
        )
    }

    /** Its package where it has no name: Android makes one up from its class then. */
    private fun label(app: ApplicationInfo): String {
        if (app.labelRes == 0 && app.nonLocalizedLabel == null) return app.packageName
        return runCatching { app.loadLabel(pm).toString() }.getOrNull()?.trim()?.ifEmpty { null } ?: app.packageName
    }

    companion object {
        val ORDER: Comparator<AndroidApp> = compareBy(String.CASE_INSENSITIVE_ORDER, AndroidApp::label).thenBy { it.pkg }

        /** What adb runs as: without it nothing could be undone. */
        const val SHELL = "com.android.shell"
    }
}
