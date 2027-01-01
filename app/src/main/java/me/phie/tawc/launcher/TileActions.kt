package me.phie.tawc.launcher

import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.RemoteFolder
import me.phie.tawc.SplitScreen
import me.phie.tawc.TawcActivity
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.AppUninstall
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.syncthing.Syncthing
import me.phie.tawc.terminal.Run
import me.phie.tawc.terminal.Runs
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look
import me.phie.tawc.ui.symbol

/** What can be done with a distro's tiles, on every page that shows them. */
class TileActions(
    private val activity: TawcActivity,
    private val scope: CoroutineScope,
    /** Asks Android to make TAWC its browser, then calls [reportBrowser]. */
    private val askBrowser: (Intent) -> Unit,
    /** Opens the page of a tile; null: that is where one is. */
    private val settings: ((String, LauncherEntry) -> Unit)?,
    /** Shows an uninstall that was started. */
    private val showRun: (Int) -> Unit,
) {
    fun launch(distro: String, entry: LauncherEntry, newWindow: Boolean = false, inBrowser: Boolean = false, beside: Boolean = false) {
        // A hardware Enter comes as a key and as the field's action.
        val now = SystemClock.uptimeMillis()
        if (now - launchedAt < DEBOUNCE_MS) return
        launchedAt = now
        val inst = Distros.get(distro) ?: InstallationStore(activity).load(distro) ?: return
        EntryLauncher.launch(activity.applicationContext, inst, entry, newWindow, inBrowser = inBrowser, beside = beside)
    }

    private class Item(val icon: Int, val label: Int, val group: Int = 0, val danger: Boolean = false, val run: () -> Unit)

    /** The menu of [entry]'s tile at [anchor]. */
    fun menu(anchor: View, distro: String, entry: LauncherEntry) {
        scope.launch {
            // Reads the package database the first time.
            val remove = withContext(Dispatchers.IO) { uninstallOf(distro, entry) }
            if (!anchor.isAttachedToWindow) return@launch
            val popup = PopupMenu(activity, anchor, Gravity.CENTER)
            popup.setForceShowIcon(true)
            val items = items(distro, entry, remove)
            items.forEachIndexed { i, item ->
                val color = if (item.danger) activity.look.bad else activity.look.ink
                val text = SpannableString(activity.getString(item.label)).apply { setSpan(ForegroundColorSpan(color), 0, length, 0) }
                popup.menu.add(item.group, i, i, text).setIcon(
                    // The menu puts it right at its edge.
                    InsetDrawable(activity.symbol(item.icon, if (item.danger) color else activity.look.muted), activity.dp(12), 0, 0, 0),
                )
            }
            androidx.core.view.MenuCompat.setGroupDividerEnabled(popup.menu, true)
            popup.setOnMenuItemClickListener {
                items[it.itemId].run()
                true
            }
            popup.show()
        }
    }

    private fun items(distro: String, entry: LauncherEntry, remove: String?): List<Item> {
        val builtin = entry.builtin
        val term = builtin == LauncherEntry.Builtin.TERM
        val syncthing = builtin == LauncherEntry.Builtin.SYNCTHING
        return listOfNotNull(
            // A tap brings a running app's window forward; this starts it again.
            Item(R.drawable.sym_add, R.string.launcher_action_new_window) { launch(distro, entry, newWindow = true) }
                .takeIf { (builtin == null || term) && entry.web == null && EntryLauncher.isRunning(distro, entry.id) },
            // Android's own split screen menu pairs apps, and all windows here are TAWC's.
            SplitScreen.offer(activity)?.takeIf { builtin == null || term || syncthing }?.let {
                val label = if (it == SplitScreen.Offer.ENTER) R.string.launcher_action_split else R.string.launcher_action_other_half
                Item(R.drawable.sym_splitscreen_right, label) { launch(distro, entry, beside = true) }
            },
            Item(R.drawable.sym_open_in_new, R.string.tile_browser_tab) { launch(distro, entry, inBrowser = true) }.takeIf { entry.web != null || syncthing },
            Item(R.drawable.sym_home, R.string.launcher_action_add_home) { pin(distro, entry) }.takeIf { builtin == null || builtin.pinnable },
            Item(R.drawable.sym_stop_circle, R.string.syncthing_action_stop) { stopSyncthing(distro) }.takeIf { syncthing && Syncthing.isRunning(distro) },
            settings?.let { open -> Item(R.drawable.sym_settings, R.string.tile_settings, 1) { open(distro, entry) }.takeIf { builtin == null || builtin.editable } },
            if (entry.hidden) Item(R.drawable.sym_visibility, R.string.launcher_action_unhide, 1) { hide(distro, entry, false) }
            else Item(R.drawable.sym_visibility_off, R.string.launcher_action_hide, 1) { hide(distro, entry, true) },
            remove?.let { Item(R.drawable.sym_delete, R.string.launcher_action_uninstall, 1, danger = true) { uninstall(distro, entry, it) } },
            Item(R.drawable.sym_delete, R.string.editor_delete, 1, danger = true) { confirmDelete(distro, entry) }
                .takeIf { entry.source == LauncherEntry.Source.SHORTCUT },
        )
    }

    // ---- home screen, hiding, Syncthing ---------------------------------

    /** Pins [entry] to Android's home screen with the name and background [PinDialog] asks for; then Android asks too. */
    fun pin(distro: String, entry: LauncherEntry) {
        scope.launch {
            val inst = Distros.get(distro) ?: return@launch
            val present = withContext(Dispatchers.IO) { EntryShortcuts.pinned(activity, distro, entry.id) }
            PinDialog(activity, scope, entry, present) { pin ->
                scope.launch {
                    when (withContext(Dispatchers.IO) { EntryShortcuts.requestPin(activity, inst, entry, pin) }) {
                        EntryShortcuts.PinResult.REQUESTED -> Unit
                        EntryShortcuts.PinResult.UPDATED -> toast(activity.getString(R.string.shortcut_pin_updated))
                        EntryShortcuts.PinResult.UNSUPPORTED -> toast(activity.getString(R.string.shortcut_pin_unsupported))
                    }
                }
            }.show()
        }
    }

    fun hide(distro: String, entry: LauncherEntry, hidden: Boolean) {
        AppLists.change(distro, entry.id) { it.copy(hidden = hidden) }
        change(distro) { e -> e.withField(entry.id, "hidden", if (hidden) true else null) }
    }

    private fun change(distro: String, change: (LauncherEntries) -> LauncherEntries) {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { LauncherStore(activity).update(distro) { e, _ -> change(e) } } }
                .onFailure { Log.w(TAG, "launcher: $it") }
            AppLists.refresh(distro)
        }
    }

    fun stopSyncthing(distro: String) {
        scope.launch {
            withContext(Dispatchers.IO) { Syncthing.stop(distro) }
            toast(activity.getString(R.string.syncthing_stopped))
        }
    }

    // ---- links from Android ----------------------------------------------

    /** Links from Android open in [entry] from now on. Android asks whether TAWC may be its browser, unless it is already. */
    fun setBrowser(distro: String, entry: LauncherEntry) {
        DefaultBrowser.set(activity, DefaultBrowser.Ref(distro, entry.id))
        val request = DefaultBrowser.androidDefaultRequest(activity)
        if (request != null) askBrowser(request) else reportBrowser()
    }

    fun unsetBrowser() {
        DefaultBrowser.set(activity, null)
        toast(activity.getString(R.string.browser_unset))
    }

    /** Says where links from Android go now. */
    fun reportBrowser() {
        val browser = DefaultBrowser.current ?: return
        val name = AppLists.of(browser.installId).value?.firstOrNull { it.id == browser.desktopId }?.name?.ifEmpty { null } ?: browser.desktopId
        if (DefaultBrowser.isAndroidDefault(activity)) return toast(activity.getString(R.string.browser_set, name))
        // Declined, or Android no longer asks after earlier refusals.
        activity.ask(
            activity.getString(R.string.browser_not_android_title), activity.getString(R.string.browser_not_android, name),
            activity.getString(R.string.browser_open_settings), no = activity.getString(R.string.browser_not_now),
        ) { runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } }
    }

    // ---- removing ----------------------------------------------------------

    /**
     * The command that uninstalls [entry] (notes/app-installer.md), or null:
     * its desktop file isn't in the rootfs, no package owns it and no catalog
     * app made it, or it's a base package. Blocking.
     */
    fun uninstallOf(distro: String, entry: LauncherEntry): String? = runCatching {
        val inst = Distros.get(distro) ?: return null
        // Syncthing's tile stands for a package without a desktop file of its own.
        if (entry.builtin == LauncherEntry.Builtin.SYNCTHING) return uninstallOf(inst, "syncthing")
        if (entry.source != LauncherEntry.Source.DESKTOP || entry.path.isEmpty()) return null
        val family = DistroRegistry.forInstallation(inst)?.appFamily ?: return null
        val rootfs = LauncherStore(activity).rootfs(distro)
        val guestPath = AppUninstall.guestPath(rootfs, entry.path) ?: return null
        val protected = protected(inst, family)
        val target = AppUninstall.targetFor(rootfs, family, guestPath, catalog(), protected) ?: return null
        AppUninstall.command(family, target, protected)
    }.onFailure { Log.w(TAG, "launcher: uninstall lookup for ${entry.id} failed", it) }.getOrNull()

    /** The same for the [app] of the catalog. */
    fun uninstallOf(inst: Installation, app: String): String? {
        val family = DistroRegistry.forInstallation(inst)?.appFamily ?: return null
        val pkg = catalog().firstOrNull { it.id == app }?.mainPackage(family)
        val target = if (pkg != null) AppUninstall.Target.Package(pkg) else AppUninstall.Target.App(app)
        return AppUninstall.command(family, target, protected(inst, family))
    }

    /** pacman's `base` package holds the whole system on Arch. */
    private fun protected(inst: Installation, family: String): List<String> =
        (DistroRegistry.forInstallation(inst)!!.basePackages + if (family == "arch") listOf("base") else emptyList()).distinct()

    private fun catalog(): List<CatalogApp> = catalog ?: AppCatalog.load(activity).also { catalog = it }

    fun uninstall(distro: String, entry: LauncherEntry, command: String) {
        uninstall(distro, entry.name.ifEmpty { entry.id }, command) {
            // A package removed from under a running Syncthing would leave it running.
            if (entry.builtin == LauncherEntry.Builtin.SYNCTHING) Syncthing.stop(distro)
        }
    }

    /** Runs [command]; the package manager asks before it removes anything. [before] is blocking. */
    fun uninstall(distro: String, name: String, command: String, before: () -> Unit) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                before()
                runCatching { AppCatalog.syncGuestFiles(activity) }.isSuccess
            }
            if (!ok) return@launch toast(activity.getString(R.string.uninstall_failed_prepare))
            Runs.start(activity, distro, Run.Kind.REMOVE, activity.getString(R.string.run_removing, name), command)?.let { showRun(it.id) }
        }
    }

    /** Deletes a website, SSH connection or own command. */
    fun confirmDelete(distro: String, entry: LauncherEntry, done: () -> Unit = {}) {
        // They stay in the settings, but need another tile.
        val folders = FolderStore(activity).load(distro).filter { it.tile == entry.id }.sortedWith(RemoteFolder.BY_NAME)
        val text = activity.getString(R.string.tile_delete_text) +
            if (folders.isEmpty()) "" else "\n\n" + activity.resources.getQuantityString(R.plurals.folders_tile_used, folders.size, folders.joinToString(", ") { it.name })
        activity.ask(
            activity.getString(R.string.tile_delete_title, entry.name.ifEmpty { entry.id }), text,
            activity.getString(R.string.editor_delete), danger = true,
        ) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { LauncherStore(activity).update(distro) { e, _ -> e.withoutShortcut(entry.id) } }.getOrNull() != null &&
                        runCatching {
                            EntryShortcuts.disablePin(activity.applicationContext, distro, entry.id, activity.getString(R.string.shortcut_entry_deleted))
                        }.let { true }
                }
                if (!ok) return@launch toast(activity.getString(R.string.editor_delete_failed))
                AppLists.refresh(distro)
                done()
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val TAG = "tawc"
        const val DEBOUNCE_MS = 500L
        var launchedAt = 0L
        @Volatile var catalog: List<CatalogApp>? = null
    }
}
