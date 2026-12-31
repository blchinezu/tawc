package me.phie.tawc.install

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import me.phie.tawc.BuildConfig
import me.phie.tawc.R
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.distro.cjkFontCommand

/**
 * After a switch to a China preset: the mirror changes where packages
 * come from, not which fonts exist, and Chinese text shows as boxes
 * without a CJK font. Offers World fonts (Install programs) and the
 * distro's own command.
 */
internal fun showCjkFontHint(activity: Activity, distro: Distro, installation: Installation) {
    val command = cjkFontCommand(distro) ?: return
    val viaApps = distro.appFamily != null && installation.method == TawcrootMethod.KEY
    val message = activity.getString(
        if (viaApps) R.string.settings_cjk_message_apps else R.string.settings_cjk_message,
    ) + "\n\n" + command
    MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.settings_cjk_title)
        .setMessage(message)
        .setPositiveButton(android.R.string.ok, null)
        .setNeutralButton(R.string.settings_cjk_copy) { _, _ ->
            activity.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("command", command))
            Toast.makeText(activity, R.string.settings_cjk_copied, Toast.LENGTH_SHORT).show()
        }
        .show()
}

/**
 * Point [installId]'s package manager at the preset [regionId] (null:
 * the built-in default) and persist the pick. Returns null on success,
 * else a message. Used by the distro's page and the debug broker's
 * `set-mirror-region`. Blocking.
 *
 * The rewrite runs inside the store's per-id lock with the READY/FAILED
 * gate checked there, so an uninstall can't start halfway, and the pick
 * is saved only when the rewrite worked. In debug builds a proxied
 * install stays proxied: the dev cache proxy is read back from the
 * current config ([MirrorProxy.detect]), since it is never persisted.
 */
internal fun applyMirrorRegion(
    context: Context,
    store: InstallationStore,
    installId: String,
    regionId: String?,
    log: (String) -> Unit = {},
): String? {
    val inst = store.load(installId) ?: return context.getString(R.string.settings_mirror_region_missing, installId)
    val distro = DistroRegistry.forInstallation(inst)
    if (distro == null || distro.mirrorRegions.isEmpty()) {
        return context.getString(R.string.settings_mirror_region_unsupported)
    }
    if (regionId != null && distro.resolveMirrorRegion(regionId) == null) {
        return context.getString(
            R.string.settings_mirror_region_unknown,
            regionId,
            distro.mirrorRegions.joinToString { it.id },
        )
    }
    val method = InstallationMethod.forKey(context, inst.method)
        ?: return context.getString(R.string.settings_mirror_region_no_method, inst.method)
    val rootfs = store.rootfsDir(installId)
    val proxy = if (BuildConfig.DEBUG) {
        distro.mirrorConfigFile
            ?.let { runCatching { File(rootfs, it).readText() }.getOrNull() }
            ?.let { MirrorProxy.detect(it) }
    } else {
        null
    }
    proxy?.let { log("mirror: keeping dev cache proxy ${it.base}") }
    var error: String? = null
    val saved = store.update(installId) { current ->
        if (current.state != Installation.State.READY && current.state != Installation.State.FAILED) {
            return@update null
        }
        try {
            distro.configureMirrors(method, rootfs.absolutePath, regionId, proxy, log)
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            return@update null
        }
        current.copy(mirrorRegion = regionId)
    }
    return error ?: if (saved == null) context.getString(R.string.settings_mirror_region_busy) else null
}
