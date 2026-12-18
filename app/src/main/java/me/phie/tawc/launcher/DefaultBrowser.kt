package me.phie.tawc.launcher

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import me.phie.tawc.Settings

/**
 * The one Linux browser that opens links from Android, whichever distro
 * it is in (notes/launcher.md "Default browser"). Picked in a browser
 * tile's long-press menu.
 *
 * To Android, TAWC itself is the browser: [OpenLinkActivity] takes
 * http(s) links and hands them to [current]. That activity is enabled
 * only while a browser is set, so TAWC doesn't offer itself for links it
 * couldn't open.
 */
internal object DefaultBrowser {
    data class Ref(val installId: String, val desktopId: String)

    /** The browser set now, or null. */
    val current: Ref?
        get() = Settings.defaultBrowser
            ?.let { EntryShortcuts.splitShortcutId(it) }
            ?.let { (installId, desktopId) -> Ref(installId, desktopId) }

    /** Make [ref] the browser, replacing any other; null for none. */
    fun set(context: Context, ref: Ref?) {
        Settings.defaultBrowser = ref?.let { EntryShortcuts.shortcutId(it.installId, it.desktopId) }
        syncComponent(context)
    }

    /** [installId] was uninstalled: its browser goes with it. */
    fun forgetInstall(context: Context, installId: String) {
        if (current?.installId == installId) set(context, null)
    }

    /** Match [OpenLinkActivity]'s enabled state to whether a browser is
     *  set. Also at process start: Android keeps the state even when the
     *  app's data was cleared. */
    fun syncComponent(context: Context) {
        val component = ComponentName(context, OpenLinkActivity::class.java)
        val state = if (current != null) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        val pm = context.packageManager
        if (pm.getComponentEnabledSetting(component) == state) return
        pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
    }

    /** Whether Android sends links to TAWC without asking. */
    fun isAndroidDefault(context: Context): Boolean =
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_BROWSER) == true

    /** Android's own question whether TAWC should be its default browser;
     *  null when it already is, or the device has no such setting. Start
     *  it for result. */
    fun androidDefaultRequest(context: Context): Intent? {
        val roles = context.getSystemService(RoleManager::class.java) ?: return null
        if (!roles.isRoleAvailable(RoleManager.ROLE_BROWSER) || roles.isRoleHeld(RoleManager.ROLE_BROWSER)) return null
        return roles.createRequestRoleIntent(RoleManager.ROLE_BROWSER)
    }

    private val WEB_LINK = Regex("https?://.+", RegexOption.IGNORE_CASE)

    /** One argument may take 128 KiB (Linux's MAX_ARG_STRLEN); the link
     *  shares it with the rest of the command line. */
    private const val MAX_LINK_BYTES = 64 * 1024

    /**
     * [raw] as the argument a browser gets, or null if it isn't a web
     * link. Any app can send one, so this is the check that it is neither
     * an option (`--x`) nor another scheme (`file:`, `javascript:`).
     */
    fun webLink(raw: String?): String? {
        val link = raw?.trim() ?: return null
        return link.takeIf {
            WEB_LINK.matches(it) && it.none(Char::isISOControl) && it.toByteArray().size <= MAX_LINK_BYTES
        }
    }
}
