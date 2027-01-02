package me.phie.tawc.pages

import android.content.Intent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.apk.InstallApkActivity
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppIcon
import me.phie.tawc.launcher.AppIcons
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.Levels
import me.phie.tawc.levels.RunLine
import me.phie.tawc.levels.RunPage
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.SearchField
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.iconButton
import me.phie.tawc.ui.label
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.update.Updates

/** Words a setting is found by besides its name: also what it was called before. */
internal object SearchWords {
    private val lines = mapOf(
        "scale" to "gui scale scaling dpi zoom size external monitor keyboard mouse",
        "text" to "terminal text scale font size",
        "fullscreen" to "start fullscreen f11 bars",
        "desk-fullscreen" to "fullscreen keyboard mouse f11 bars",
        "screen-on" to "keep screen on awake",
        "resolution" to "render sharpness display",
        "min-rate" to "refresh rate hz fps minimum",
        "graphics" to "graphics driver backend gpu vulkan zink libhybris mesa",
        "blur" to "recents blur privacy windows",
        "keyboard-button" to "floating keyboard button",
        "keyboard-start" to "show keyboard at start",
        "touch" to "pointer emulation mouse touch cursor",
        "pen" to "stylus s pen mouse",
        "foreground" to "battery throttle unfocused",
        "background" to "battery throttle pause freeze",
        "after" to "battery close stop time minutes",
        "force-close" to "battery kill unsaved",
        "charging" to "battery plugged power",
    )

    /** Every word [query] has starts a word of [text]. */
    fun matches(query: String, text: String): Boolean {
        val words = query.lowercase().split(WORDS).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val there = text.lowercase().split(WORDS)
        return words.all { w -> there.any { it.startsWith(w) } }
    }

    fun of(line: RunLine): String = lines[line.id].orEmpty()

    private val WORDS = Regex("[^\\p{L}\\p{N}]+")
}

/** Apps of all distros that are open, settings, and everything else that has a page (notes/home.md). */
class SearchPage(host: PageHost, route: Route) : Page(host, route) {
    private val askBrowser: ActivityResultLauncher<Intent> = asks("browser", ActivityResultContracts.StartActivityForResult()) { actions.reportBrowser() }
    private val actions: TileActions = TileActions(
        activity, scope, { askBrowser.launch(it) }, { distro, e -> open(Route.app(distro, e.id)) }, { distro, e -> open(GroupPage.fresh(distro, tile = e.id)) }, { open(Route(Route.Kind.LOG, it.toString())) },
    )
    private lateinit var field: SearchField
    private lateinit var scroll: PageColumn
    private var top: Pair<Installation, LauncherEntry>? = null

    /** The settings shown are those of the distro whose apps are shown. */
    private val inst: Installation? = Distros.now(host.activity).let { OpenDistro.resolve(it) }?.takeIf { it.state == Installation.State.READY }
    private val level: Level = inst?.let { Level.Distro(it.id) } ?: Level.Everywhere
    private val lines = RunRows(host.activity, level)

    private class Place(val title: Int, val detail: Int, val icon: Int, val words: String, val go: () -> Unit)

    override fun create(): View {
        field = SearchField(context, str(R.string.apps_search)) { show() }
        field.text = route.a
        field.edit.setOnEditorActionListener { _, action, event ->
            val enter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
            if (action != EditorInfo.IME_ACTION_SEARCH && !enter) return@setOnEditorActionListener false
            top?.let { (inst, e) -> actions.launch(inst.id, e) }
            true
        }
        scroll = if (host.wide) PageColumn(context, 20, 28, 680) else PageColumn(context)
        for (i in Distros.now(context)) if (AppLists.of(i.id).value == null && allowed(i)) AppLists.refresh(i.id)
        for (i in Distros.now(context)) follow(AppLists.of(i.id)) { show() }
        scope.launch {
            levelChanges().collectLatest {
                val chain = Levels.load(context, level) ?: return@collectLatest
                lines.show(chain, Levels.below(context, level) { !it.locked || DistroLock.isUnlocked(it.id) })
            }
        }
        show()
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(16), dp(2))
                addView(context.iconButton(R.drawable.sym_arrow_back, str(R.string.action_back)) { host.back() })
                addView(field, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).also { it.marginStart = dp(4) })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    private fun allowed(i: Installation) = i.state == Installation.State.READY && DistroLock.allows(context, i)

    override fun onShow() {
        if (field.text.isNotEmpty() && scroll.column.hasFocus()) return
        field.edit.requestFocus()
        field.edit.post { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field.edit, 0) }
        show()
    }

    override fun onHide() {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
    }

    private fun show() {
        if (!::scroll.isInitialized) return
        val q = field.text.trim()
        scroll.column.removeAllViews()
        top = null
        if (q.isEmpty()) {
            scroll.add(context.label(str(R.string.search_try)))
            scroll.add(context.note(str(R.string.search_try_text)).apply { setPadding(dp(6), 0, dp(6), 0) })
            return
        }
        val all = Distros.now(context).filter(::allowed)
        // The distro one is in comes first.
        val found = all.sortedByDescending { it.id == inst?.id }.flatMap { i -> LauncherEntry.filter(AppLists.of(i.id).value.orEmpty(), showHidden = false, q).map { i to it } }
            // What starts with it beats what only has it in its description, wherever it is.
            .sortedBy { (_, e) -> if (e.hidden) 2 else if (e.name.startsWith(q, ignoreCase = true)) 0 else 1 }
        top = found.firstOrNull()
        val apps = found.take(MOST).map { (i, e) ->
            val name = DistroRegistry.displayLabel(i)
            context.row(e.name.ifEmpty { e.id }, if (e.hidden) str(R.string.search_hidden, name) else name) { actions.launch(i.id, e) }
                .leading(AppIcon(context, AppIcons.SMALL).show(e)).apply {
                    setOnLongClickListener {
                        actions.menu(this, i.id, e)
                        true
                    }
                    setOnContextClickListener {
                        actions.menu(this, i.id, e)
                        true
                    }
                }
        }
        val settings = RunLine.all.filter { lines.works(it) && SearchWords.matches(q, "${str(it.main.title)} ${str(it.main.section)} ${SearchWords.of(it)}") }.map { line ->
            lines.row(line).also { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        }
        val more = places().filter { SearchWords.matches(q, "${str(it.title)} ${if (it.detail == 0) "" else str(it.detail)} ${it.words}") }.map { p ->
            context.row(str(p.title), if (p.detail == 0) null else str(p.detail), p.icon, go = true) { p.go() }
        }
        if (apps.isNotEmpty()) {
            scroll.add(context.label(str(R.string.search_apps)))
            scroll.add(context.group(*apps.toTypedArray()))
        }
        if (settings.isNotEmpty()) {
            scroll.add(context.label(if (inst == null) str(R.string.search_settings_everywhere) else str(R.string.search_settings, DistroRegistry.displayLabel(inst))))
            scroll.add(context.group(*settings.toTypedArray()))
        }
        if (more.isNotEmpty()) {
            scroll.add(context.label(str(R.string.search_more)))
            scroll.add(context.group(*more.toTypedArray()))
        }
        if (apps.isEmpty() && settings.isEmpty() && more.isEmpty()) {
            scroll.add(context.note(str(R.string.search_none, q)).apply { setPadding(dp(6), dp(18), dp(6), 0) })
        }
    }

    private fun to(kind: Route.Kind, a: String = "") = { open(Route(kind, a)) }

    private fun places(): List<Place> {
        val here = inst?.id
        val terminal = inst != null && isTerminalReady(inst)
        return listOfNotNull(
            Place(R.string.set_theme, R.string.place_settings, R.drawable.sym_contrast, "dark light black appearance night") { host.go(me.phie.tawc.pages.Place.SETTINGS) },
            Place(R.string.run_page_display, R.string.run_everywhere, R.drawable.sym_aspect_ratio, "settings", to(RunPage.DISPLAY)),
            Place(R.string.run_page_input, R.string.run_everywhere, R.drawable.sym_keyboard, "settings opacity button", to(RunPage.INPUT)),
            Place(R.string.run_page_power, R.string.run_everywhere, R.drawable.sym_battery_saver, "settings energy", to(RunPage.POWER)),
            Place(R.string.set_sound, R.string.set_device, R.drawable.sym_volume_up, "audio pipewire speaker output input record", to(Route.Kind.SOUND)),
            Place(R.string.set_camera, R.string.place_settings, R.drawable.sym_photo_camera, "webcam video") { host.go(me.phie.tawc.pages.Place.SETTINGS) },
            Place(R.string.set_notifications, R.string.set_device, R.drawable.sym_notifications, "dbus alerts", to(Route.Kind.NOTIFICATIONS)),
            Place(R.string.set_networks, R.string.search_networks, R.drawable.sym_vpn_lock, "vpn wifi wi-fi exit node route traffic", to(Route.Kind.NETWORKS)),
            Place(R.string.set_links, R.string.set_device, R.drawable.sym_open_in_new, "default browser web url", to(Route.Kind.LINKS)),
            Place(R.string.set_mobile_data, R.string.place_settings, R.drawable.sym_download, "sync roaming metered") { host.go(me.phie.tawc.pages.Place.SETTINGS) },
            Place(R.string.set_lock_password, R.string.set_device, R.drawable.sym_password, "fingerprint pin", to(Route.Kind.LOCK_PASSWORD)),
            Place(R.string.set_install_apk, R.string.set_install_apk_detail, R.drawable.sym_inventory_2, "android app sideload package adb play protect") { activity.startActivity(InstallApkActivity.pick(activity)) },
            Place(R.string.update_check, R.string.set_about, R.drawable.sym_update, "tawc new version upgrade github", to(Route.Kind.ABOUT)).takeIf { Updates.exist },
            Place(R.string.set_debloater, R.string.set_debloater_detail, R.drawable.sym_android, "uninstall disable packages adb") { SettingsPage.debloater(activity, ::open) },
            Place(R.string.set_troubleshooting, R.string.set_troubleshooting_detail, R.drawable.sym_build, "x11 magenta pink buffers shm", to(Route.Kind.TROUBLESHOOTING)),
            Place(R.string.set_about, 0, R.drawable.sym_info, "version license licenses", to(Route.Kind.ABOUT)),
            Place(R.string.running_processes, R.string.running_processes_detail, R.drawable.sym_memory, "task manager tasks cpu ram kill", to(Route.Kind.PROCESSES)),
            Place(R.string.distros_add, R.string.place_distros, R.drawable.sym_add, "install new distro debian ubuntu arch linux", to(Route.Kind.SETUP)),
            here?.let { Place(R.string.groups_title, R.string.place_apps, R.drawable.sym_grid_view, "group tiles category folder arrange order sort websites programs terminals", to(Route.Kind.GROUPS, it)) },
            here?.let { Place(R.string.distro_storage, R.string.place_distros, R.drawable.sym_storage, "distro info size disk usage space", to(Route.Kind.STORAGE, it)) },
            here?.takeIf { terminal }?.let { Place(R.string.distro_install, R.string.distro_install_detail, R.drawable.sym_apps, "packages apps software", to(Route.Kind.INSTALL_APPS, it)) },
            here?.takeIf { terminal }?.let { id -> Place(R.string.distro_update, R.string.search_update, R.drawable.sym_update, "upgrade packages apt pacman") { DistroPage.update(activity, id) { open(Route(Route.Kind.LOG, it.toString())) } } },
            here?.takeIf { terminal }?.let { Place(R.string.distro_sync, R.string.place_distros, R.drawable.sym_sync, "syncthing passphrase devices", to(Route.Kind.SYNC, it)) },
            here?.takeIf { terminal }?.let { Place(R.string.distro_remote, R.string.place_distros, R.drawable.sym_lan, "ssh relay login", to(Route.Kind.REMOTE, it)) },
            here?.let { Place(R.string.distro_folders, R.string.search_folders, R.drawable.sym_folder_shared, "bind mounts binds storage sdcard downloads files", to(Route.Kind.DISTRO, it)) },
            here?.takeIf { terminal }?.let { Place(R.string.title_folders, R.string.search_remote_folders, R.drawable.sym_dns, "ssh sftp sshfs mount nas server network drive files", to(Route.Kind.FOLDERS, it)) },
            here?.let { Place(R.string.distro_mirror, R.string.place_distros, R.drawable.sym_cloud, "package mirror region", to(Route.Kind.DISTRO, it)) },
            here?.let { Place(R.string.distro_ando, R.string.distro_ando_detail, R.drawable.sym_android, "ando", to(Route.Kind.DISTRO, it)) },
        )
    }

    private fun to(page: RunPage) = { open(Route.run(Level.Everywhere, page)) }

    private companion object {
        const val MOST = 12
    }
}
