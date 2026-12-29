package me.phie.tawc.launcher

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.FileObserver
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.debloat.DebloatLink
import me.phie.tawc.syncthing.Syncthing
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.apps.AppUninstall
import me.phie.tawc.apps.CatalogApp
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.ui.plainIconButton
import me.phie.tawc.ui.searchPill
import me.phie.tawc.ui.verticalLp
import java.io.File

/**
 * The home screen's apps tab: an alphabetical icon grid of installed
 * `.desktop` apps for one distro, plus the app's built-in entries
 * ([LauncherEntry.Builtin]). The Rust compositor library does the
 * actual scanning and name sort ([LauncherEntry.scan]); Kotlin here
 * just renders + filters + dispatches launches.
 *
 * Layout is Android-launcher-like: an always-visible search bar
 * ("Search <distro>"), then a grid of icons with single-line names (no
 * descriptions). The bar filters the grid; Enter launches the top
 * match, ✕ or Back clears it, and typing on a hardware keyboard with
 * nothing focused types into it. Tap launches, or brings a running
 * app's window forward; long-press opens a per-entry action menu (New
 * window, Add to home screen, Set as default browser, Edit, Hide/Unhide,
 * Uninstall; assembled in [entryActionsFor]). The home `+` menu drives Show
 * hidden ([showingHidden]) and Add entry ([addEntry]). Frecency and
 * window-list integration are deferred (see notes/launcher.md
 * "Future UX").
 *
 * Launches are fire-and-forget via [EntryLauncher], whose process-wide
 * scope outlives the pane. The list is rescanned on every show and
 * resume, so packages installed from the terminal show up.
 *
 * Hidden entries ([LauncherEntry.hidden], from the [LauncherStore]) are
 * filtered here in Kotlin, not in the Rust scanner — the scanner is
 * shared with window icon/title resolution, which must keep seeing
 * hidden apps (notes/launcher.md).
 */
internal class AppsPane(
    private val activity: AppCompatActivity,
    private var installation: Installation,
    private val host: Host,
) {

    interface Host {
        /** Start the entry editor for result; RESULT_OK → [rescan]. */
        fun openEditor(intent: Intent)
        /** Grid scrolled; hide the FAB going down, show it going up. */
        fun onGridScrolled(down: Boolean)
        /** New terminal tab running [exec], labelled [label]. */
        fun openCommand(exec: String, label: String)
        /** Start [DefaultBrowser.androidDefaultRequest] for result, then
         *  call [reportDefaultBrowser]. */
        fun askAndroidDefaultBrowser(request: Intent)
    }

    private val store = InstallationStore(activity)
    private val launcherStore = LauncherStore(store)
    private val density = activity.resources.displayMetrics.density
    private val pad = (16 * density).toInt()

    private val searchField: EditText
    private val clearButton: View
    private val grid: RecyclerView
    private val gridLayout: GridLayoutManager
    private val adapter = EntryAdapter()
    private val emptyView: TextView

    /** Full app list (from the last scan). Filtered subset is rebuilt on every keystroke. */
    private var allEntries: List<LauncherEntry> = emptyList()
    private var filteredEntries: List<LauncherEntry> = emptyList()

    /** Render hidden entries (dimmed, in sort position). Transient
     *  per-pane state, deliberately not persisted. */
    private var showHidden = false

    /** The first scan is done (until then the empty view says loading). */
    private var loaded = false

    /** UI scope for loading + search filtering. Cancelled on [destroy]. */
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val iconSizePx = (ICON_SIZE_DP * density).toInt()

    /** `?attr/colorControlNormal`, for a bare tile glyph (Task manager). */
    private val controlTint: ColorStateList? = TypedValue().let {
        activity.theme.resolveAttribute(androidx.appcompat.R.attr.colorControlNormal, it, true)
        if (it.resourceId != 0) activity.getColorStateList(it.resourceId) else ColorStateList.valueOf(it.data)
    }
    private val iconLoader = IconLoader(uiScope, iconSizePx)

    /** A hardware Enter arrives both as a key event and as the IME
     *  editor action (~10ms apart); without a debounce one press
     *  launches twice. */
    private var lastLaunchMs = 0L

    val view: LinearLayout

    val searchHasFocus: Boolean get() = searchField.hasFocus()

    init {
        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // Soaks up the window's initial focus, which would otherwise
            // land in the search field: it takes focus only on a tap or
            // hardware typing ([onUnhandledKey]).
            isFocusableInTouchMode = true
            // Out of touch mode (key input) the highlight would grey the
            // whole page.
            defaultFocusHighlightEnabled = false
        }

        clearButton = activity.plainIconButton(R.drawable.ic_close, activity.getString(R.string.action_clear_search)) {
            clearSearch()
        }.apply { visibility = View.INVISIBLE }
        searchField = EditText(activity).apply {
            hint = activity.getString(R.string.hint_search)
            textSize = 16f
            isSingleLine = true
            background = null
            imeOptions = EditorInfo.IME_ACTION_GO
            isFocusableInTouchMode = true
            doAfterTextChanged {
                clearButton.visibility = if (it.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
                applyFilter()
                grid.scrollToPosition(0)
            }
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (isEnter) { launchTop(); true } else false
            }
        }
        view.addView(
            activity.searchPill(searchField, clearButton),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also {
                it.setMargins(pad, pad * 3 / 4, pad, pad / 2)
            },
        )

        emptyView = TextView(activity).apply {
            text = activity.getString(R.string.launcher_loading_apps)
            textSize = 14f
            alpha = 0.7f
            setPadding(pad, pad / 2, pad, 0)
        }
        view.addView(emptyView, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))

        gridLayout = GridLayoutManager(activity, MIN_COLUMNS)
        grid = EdgeFadeRecyclerView(activity).apply {
            layoutManager = gridLayout
            adapter = this@AppsPane.adapter
            // Room past the last row, so it can scroll clear of the FAB.
            setPadding(pad / 2, pad / 4, pad / 2, (BOTTOM_CLEARANCE_DP * density).toInt())
            clipToPadding = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(pad)
            overScrollMode = View.OVER_SCROLL_NEVER
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) host.onGridScrolled(dy > 0)
                }
            })
            // Columns follow the width (rotation, split screen).
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val columns = maxOf(MIN_COLUMNS, v.width / (CELL_MIN_WIDTH_DP * density).toInt())
                if (columns != gridLayout.spanCount) v.post { gridLayout.spanCount = columns }
            }
        }
        view.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        rescan()
        uiScope.launch { WebApps.iconsFound.drop(1).collect { rescan() } }
        uiScope.launch { me.phie.tawc.sync.SyncEngine.changes.drop(1).collect { rescan() } }
    }

    fun onResume() {
        store.load(installation.id)?.let { installation = it }
        rescan()
    }

    fun destroy() {
        watcher?.stopWatching()
        view.removeCallbacks(rescanSoon)
        uiScope.cancel()
    }

    /**
     * Clear the query, drop the IME and give up focus. Returns whether
     * there was a query (Back clears it before leaving).
     */
    fun clearSearch(): Boolean {
        val had = searchField.text.isNotEmpty()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchField.windowToken, 0)
        view.requestFocus()
        searchField.text.clear()
        return had
    }

    /** Take focus off the search field (the apps tab was just shown). */
    fun unfocus() {
        view.requestFocus()
    }

    /**
     * A key nothing focused consumed (hardware keyboard): a printable
     * character goes into the search field, launcher-style.
     */
    fun onUnhandledKey(event: KeyEvent): Boolean {
        if (searchField.hasFocus() || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        val c = event.unicodeChar
        if (c == 0 || Character.isISOControl(c) || Character.isWhitespace(c)) return false
        searchField.requestFocus()
        searchField.append(String(Character.toChars(c)))
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(searchField, InputMethodManager.SHOW_IMPLICIT)
        return true
    }

    /** Hidden entries that exist (for the home `+` menu's Show hidden). */
    val hiddenEntries: Int get() = hiddenCount()

    /** Hidden entries shown, dimmed, in their sort position. */
    var showingHidden: Boolean
        get() = showHidden
        set(value) {
            if (showHidden == value) return
            showHidden = value
            applyFilter()
        }

    /** The entry editor for a new shortcut (the home `+` menu's Add entry). */
    fun addEntry() = openEditor(null)

    /** The editor for a new website as an app (Add website). */
    fun addWebsite() = openEditor(null, web = true)

    private var rescanJob: Job? = null

    fun rescan() {
        val inst = installation
        // An older scan would undo what this one, or a Hide, shows.
        rescanJob?.cancel()
        rescanJob = uiScope.launch {
            allEntries = withContext(Dispatchers.IO) {
                iconLoader.dropStale()
                LauncherEntry.list(activity, inst)
            }
            loaded = true
            applyFilter()
            watchApps()
        }
    }

    private var watched: List<File> = emptyList()
    private var watcher: FileObserver? = null
    private val rescanSoon = Runnable { rescan() }

    /**
     * Rescan when apps come or go while this pane isn't looked at (`apt`
     * in a terminal): the scan also decides which app opens a file
     * ([FileDefaults]).
     */
    private fun watchApps() {
        val rootfs = launcherStore.rootfs(installation.id)
        val dirs = APP_DIRS.map { File(rootfs, it) }.filter { it.isDirectory }
        if (dirs == watched) return
        watcher?.stopWatching()
        watched = dirs
        watcher = if (dirs.isEmpty()) null else {
            val mask = FileObserver.CLOSE_WRITE or FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO
            object : FileObserver(dirs, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path?.endsWith(".desktop") != true) return
                    view.removeCallbacks(rescanSoon)
                    view.postDelayed(rescanSoon, RESCAN_DELAY_MS)
                }
            }.also { it.startWatching() }
        }
    }

    /** Hidden entries that actually exist (stale ids don't count). */
    private fun hiddenCount(): Int = allEntries.count { it.hidden }

    /** Re-filter [allEntries] against hide state + the search field
     *  ([LauncherEntry.filter]) and re-render. */
    private fun applyFilter() {
        filteredEntries = LauncherEntry.filter(allEntries, showHidden, searchField.text.toString())
        renderList()
    }

    private fun renderList() {
        adapter.submit(filteredEntries)
        if (!loaded) return
        if (filteredEntries.isNotEmpty()) {
            emptyView.visibility = View.GONE
            return
        }
        val hidden = hiddenCount()
        emptyView.text = when {
            searchField.text.isNotBlank() -> activity.getString(R.string.launcher_no_matches)
            // Every entry is hidden (show-hidden off): say why the grid
            // is empty.
            hidden > 0 -> activity.getString(R.string.launcher_no_launchable_apps) + "\n" +
                activity.getString(R.string.launcher_hidden_count_hint, hidden)
            else -> activity.getString(R.string.launcher_no_launchable_apps)
        }
        emptyView.visibility = View.VISIBLE
    }

    /** The editor for [entry], or a new shortcut when null. */
    private fun openEditor(entry: LauncherEntry?, web: Boolean = entry?.web != null) {
        val i = Intent(activity, EntryEditorActivity::class.java)
            .putExtra(EntryEditorActivity.EXTRA_ID, installation.id)
            .putExtra(EntryEditorActivity.EXTRA_WEB, web)
        if (entry != null) i.putExtra(EntryEditorActivity.EXTRA_ENTRY, entry.id)
        host.openEditor(i)
    }

    /**
     * One long-press menu item. Assembled per entry by [entryActionsFor];
     * conditional items are dropped there (`takeIf`/`listOfNotNull`).
     */
    private data class EntryAction(
        val label: CharSequence,
        val run: () -> Unit,
    )

    private fun entryActionsFor(entry: LauncherEntry, uninstall: Uninstall?): List<EntryAction> {
        val hidden = entry.hidden
        val builtin = entry.builtin
        return listOfNotNull(
            // A tap brings a running app's window forward; this starts it again.
            EntryAction(activity.getString(R.string.launcher_action_new_window)) { launchEntry(entry, newWindow = true) }
                .takeIf { builtin == null && !entry.terminal && entry.web == null && EntryLauncher.isRunning(installation.id, entry.id) },
            EntryAction(activity.getString(R.string.web_open_in_browser)) { launchEntry(entry, inBrowser = true) }
                .takeIf { entry.web != null || builtin == LauncherEntry.Builtin.SYNCTHING },
            EntryAction(activity.getString(R.string.launcher_action_add_home)) { pinEntry(entry) }
                .takeIf { builtin == null || builtin.pinnable },
            EntryAction(activity.getString(R.string.syncthing_action_stop)) { stopSyncthing() }
                .takeIf { builtin == LauncherEntry.Builtin.SYNCTHING && Syncthing.isRunning(installation.id) },
            when {
                !entry.browser -> null
                DefaultBrowser.current == DefaultBrowser.Ref(installation.id, entry.id) ->
                    EntryAction(activity.getString(R.string.launcher_action_unset_browser)) {
                        DefaultBrowser.set(activity, null)
                        Toast.makeText(activity, R.string.browser_unset, Toast.LENGTH_SHORT).show()
                    }
                else -> EntryAction(activity.getString(R.string.launcher_action_set_browser)) { setDefaultBrowser(entry) }
            },
            // Scanned entries and Syncthing's get field overrides, shortcuts
            // are edited whole; all live in the LauncherStore.
            EntryAction(activity.getString(R.string.launcher_action_edit)) { openEditor(entry) }
                .takeIf { builtin == null || builtin.editable },
            if (hidden) {
                EntryAction(activity.getString(R.string.launcher_action_unhide)) { setEntryHidden(entry, false) }
            } else {
                EntryAction(activity.getString(R.string.launcher_action_hide)) { setEntryHidden(entry, true) }
            },
            uninstall?.let { u -> EntryAction(activity.getString(R.string.launcher_action_uninstall)) { uninstall(entry, u) } },
        )
    }

    private fun showEntryMenu(entry: LauncherEntry) {
        uiScope.launch {
            // Reads the package database the first time; later menus hit the cache.
            val uninstall = withContext(Dispatchers.IO) {
                runCatching { uninstallFor(entry) }
                    .onFailure { Log.w("tawc", "launcher: uninstall lookup for ${entry.id} failed", it) }
                    .getOrNull()
            }
            val actions = entryActionsFor(entry, uninstall)
            if (actions.isEmpty()) return@launch
            AlertDialog.Builder(activity)
                .setTitle(entry.name.ifEmpty { entry.id })
                .setItems(actions.map { it.label }.toTypedArray()) { _, which ->
                    actions[which].run()
                }
                .show()
        }
    }

    /** Links from Android open in [entry] from now on. Android asks
     *  whether TAWC may be its default browser, unless it is already. */
    private fun setDefaultBrowser(entry: LauncherEntry) {
        DefaultBrowser.set(activity, DefaultBrowser.Ref(installation.id, entry.id))
        val request = DefaultBrowser.androidDefaultRequest(activity)
        if (request != null) host.askAndroidDefaultBrowser(request) else reportDefaultBrowser()
    }

    /** Say where links from Android go now. */
    fun reportDefaultBrowser() {
        val browser = DefaultBrowser.current ?: return
        val name = allEntries.firstOrNull { it.id == browser.desktopId }?.name?.ifEmpty { null } ?: browser.desktopId
        if (DefaultBrowser.isAndroidDefault(activity)) {
            Toast.makeText(activity, activity.getString(R.string.browser_set, name), Toast.LENGTH_LONG).show()
            return
        }
        // Declined, or Android no longer asks after earlier refusals.
        AlertDialog.Builder(activity)
            .setTitle(R.string.browser_not_android_title)
            .setMessage(activity.getString(R.string.browser_not_android, name))
            .setPositiveButton(R.string.browser_open_settings) { _, _ ->
                runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            }
            .setNegativeButton(R.string.browser_not_now, null)
            .show()
    }

    /** An entry's uninstall: the `uninstall.sh` command line. */
    private class Uninstall(val command: String)

    /** Catalog apps, for the ones installed outside the package manager. */
    private var catalog: List<CatalogApp>? = null

    /**
     * How to uninstall a scanned [entry] (notes/app-installer.md), or
     * null: its desktop file isn't in the rootfs, no package owns it
     * and no catalog app made it, or it's a base package. Blocking.
     */
    private fun uninstallFor(entry: LauncherEntry): Uninstall? {
        // These tiles stand for a package without a desktop file of its own.
        val app = when (entry.builtin) {
            LauncherEntry.Builtin.SYNCTHING -> "syncthing"
            LauncherEntry.Builtin.DEBLOATER -> "android-debloater"
            else -> null
        }
        if (app == null && (entry.source != LauncherEntry.Source.DESKTOP || entry.path.isEmpty())) return null
        val distro = DistroRegistry.forInstallation(installation) ?: return null
        val family = distro.appFamily ?: return null
        val rootfs = launcherStore.rootfs(installation.id)
        // pacman's `base` meta package holds the whole system on Arch.
        val protected = (distro.basePackages + if (family == "arch") listOf("base") else emptyList()).distinct()
        val apps = catalog ?: AppCatalog.load(activity).also { catalog = it }
        if (app != null) {
            val pkg = apps.firstOrNull { it.id == app }?.mainPackage(family) ?: return null
            return Uninstall(AppUninstall.command(family, AppUninstall.Target.Package(pkg), protected))
        }
        val guestPath = AppUninstall.guestPath(rootfs, entry.path) ?: return null
        val target = AppUninstall.targetFor(rootfs, family, guestPath, apps, protected) ?: return null
        return Uninstall(AppUninstall.command(family, target, protected))
    }

    /** Open a terminal tab running [u]: the scripts go into the guest first. */
    private fun uninstall(entry: LauncherEntry, u: Uninstall) {
        uiScope.launch {
            val ok = withContext(Dispatchers.IO) {
                // A package removed from under a running Syncthing would leave it running.
                if (entry.builtin == LauncherEntry.Builtin.SYNCTHING) Syncthing.stop(installation.id)
                // Its key goes with adb: nothing may stay paired behind it.
                if (entry.builtin == LauncherEntry.Builtin.DEBLOATER && DebloatLink.isPaired(installation.id)) DebloatLink.forget(installation)
                runCatching { AppCatalog.syncGuestFiles(activity) }.isSuccess
            }
            if (!ok) {
                Toast.makeText(activity, R.string.uninstall_failed_prepare, Toast.LENGTH_LONG).show()
                return@launch
            }
            host.openCommand(u.command, activity.getString(R.string.uninstall_tab_label, entry.name.ifEmpty { entry.id }))
        }
    }

    /** The tile's Stop Syncthing: its own shutdown first, off the main thread. */
    private fun stopSyncthing() {
        val id = installation.id
        uiScope.launch {
            withContext(Dispatchers.IO) { Syncthing.stop(id) }
            Toast.makeText(activity, R.string.syncthing_stopped, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Put [entry] on the home screen, as an icon ([EntryShortcuts]) or as
     * a widget without a background ([EntryWidget]), under a name asked
     * for here; the name in TAWC stays. Then the system pin sheet takes
     * over.
     */
    private fun pinEntry(entry: LauncherEntry) {
        val inst = installation
        uiScope.launch {
            val (iconName, widgetName) = withContext(Dispatchers.IO) {
                EntryShortcuts.pinnedName(activity, inst.id, entry.id) to EntryWidget.nameOf(activity, inst.id, entry.id)
            }
            askPinName(entry, iconName, widgetName) { name, asWidget ->
                // Icon decode is I/O.
                uiScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        if (asWidget) EntryWidget.requestPin(activity, inst, entry, name)
                        else EntryShortcuts.requestPin(activity, inst, entry, name)
                    }
                    val toast = when (result) {
                        EntryShortcuts.PinResult.REQUESTED -> null
                        EntryShortcuts.PinResult.UPDATED -> R.string.shortcut_pin_updated
                        EntryShortcuts.PinResult.UNSUPPORTED -> R.string.shortcut_pin_unsupported
                    }
                    toast?.let { Toast.makeText(activity, it, Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    /** [iconName], [widgetName]: the name of what [entry] has on the home screen already. */
    private fun askPinName(entry: LauncherEntry, iconName: String?, widgetName: String?, onName: (String, Boolean) -> Unit) {
        val field = EditText(activity).apply {
            setText(widgetName ?: iconName ?: entry.name.ifEmpty { entry.id })
            setSelectAllOnFocus(true)
            hint = activity.getString(R.string.shortcut_pin_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            isSingleLine = true
        }
        val canBePlain = EntryWidget.isSupported(activity)
        val plain = CheckBox(activity).apply {
            text = activity.getString(R.string.shortcut_pin_plain)
            isChecked = canBePlain && EntryWidget.isPreferred(activity)
        }
        fun line(textRes: Int) = TextView(activity).apply {
            setText(textRes)
            textSize = 13f
            alpha = 0.7f
        }
        val exists = line(R.string.shortcut_pin_exists)
        val gap = (8 * density).toInt()
        val pad = (20 * density).toInt()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.launcher_action_add_home)
            .setView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, 0, pad, 0)
                addView(field, verticalLp(MATCH_PARENT, WRAP_CONTENT, gap))
                if (canBePlain) {
                    addView(plain, verticalLp(MATCH_PARENT, WRAP_CONTENT))
                    addView(line(R.string.shortcut_pin_plain_detail), verticalLp(MATCH_PARENT, WRAP_CONTENT, gap))
                }
                addView(exists, verticalLp(MATCH_PARENT, WRAP_CONTENT))
            })
            .setPositiveButton(R.string.shortcut_pin_add) { _, _ ->
                if (canBePlain) EntryWidget.setPreferred(activity, plain.isChecked)
                onName(field.text.toString().trim().ifEmpty { entry.name.ifEmpty { entry.id } }, plain.isChecked)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        fun showWhatItDoes() {
            val isThere = (if (plain.isChecked) widgetName else iconName) != null
            exists.visibility = if (isThere) View.VISIBLE else View.GONE
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setText(if (isThere) R.string.shortcut_pin_rename else R.string.shortcut_pin_add)
        }
        plain.setOnCheckedChangeListener { _, _ -> showWhatItDoes() }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        showWhatItDoes()
        field.requestFocus()
    }

    /**
     * Persist hide/unhide through the store's locked read-modify-write,
     * then flip the entry in place. A failed write (lost race against
     * uninstall, unwritable store) leaves the list as-is.
     */
    private fun setEntryHidden(entry: LauncherEntry, hidden: Boolean) {
        val id = installation.id
        uiScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    launcherStore.update(id) { e, _ -> e.withField(entry.id, "hidden", if (hidden) true else null) }
                }.getOrNull() != null
            }
            if (!ok) return@launch
            allEntries = allEntries.map { if (it.id == entry.id) it.copy(hidden = hidden) else it }
            applyFilter()
            // A scan that runs may have read the store before.
            if (rescanJob?.isActive == true) rescan()
        }
    }

    /**
     * With clipToPadding off, View still draws fading edges at the
     * padding lines (mid-row at the bottom); the offsets move them to
     * the view's real edges.
     */
    private class EdgeFadeRecyclerView(context: Context) : RecyclerView(context) {
        override fun isPaddingOffsetRequired() = !clipToPadding
        override fun getTopPaddingOffset() = -paddingTop
        override fun getBottomPaddingOffset() = paddingBottom
    }

    private class Cell(val root: LinearLayout, val icon: ImageView, val label: TextView) :
        RecyclerView.ViewHolder(root)

    /** Grid cells: icon over a one-line, end-ellipsized name. */
    private inner class EntryAdapter : RecyclerView.Adapter<Cell>() {
        private var entries: List<LauncherEntry> = emptyList()

        fun submit(entries: List<LauncherEntry>) {
            this.entries = entries
            notifyDataSetChanged()
        }

        override fun getItemCount() = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Cell {
            val cellPad = (8 * density).toInt()
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(cellPad, cellPad, cellPad, cellPad)
                isClickable = true
                isFocusable = true
                isLongClickable = true
                val ripple = TypedValue()
                activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                setBackgroundResource(ripple.resourceId)
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            val icon = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            root.addView(icon, LinearLayout.LayoutParams(iconSizePx, iconSizePx).also { it.bottomMargin = cellPad * 3 / 4 })
            val label = TextView(activity).apply {
                textSize = 12f
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_HORIZONTAL
            }
            root.addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return Cell(root, icon, label)
        }

        override fun onBindViewHolder(cell: Cell, position: Int) {
            val entry = entries[position]
            val name = entry.name.ifEmpty { entry.id }
            cell.label.text = name
            cell.root.contentDescription = name
            cell.root.alpha = if (entry.hidden) 0.5f else 1f
            cell.root.setOnClickListener { launchEntry(entry) }
            cell.root.setOnLongClickListener { showEntryMenu(entry); true }
            val builtin = entry.builtin
            cell.icon.background = null
            cell.icon.imageTintList = null
            cell.icon.setPadding(0, 0, 0, 0)
            if (builtin != null && entry.iconPath.isEmpty()) {
                cell.icon.tag = null
                cell.icon.setImageResource(builtin.iconRes)
                if (builtin.fullColorIcon) {
                    // A logo, shown as an app's own icon is.
                } else if (builtin.opensTerminal) {
                    // White on a round black tile, like a terminal entry.
                    cell.icon.setBackgroundResource(R.drawable.builtin_icon_bg)
                    cell.icon.imageTintList = ColorStateList.valueOf(Color.WHITE)
                    val inset = iconSizePx / 4
                    cell.icon.setPadding(inset, inset, inset, inset)
                } else {
                    // The vector's own theme tint was cleared above.
                    cell.icon.imageTintList = controlTint
                    val inset = iconSizePx / 8
                    cell.icon.setPadding(inset, inset, inset, inset)
                }
                return
            }
            iconLoader.load(
                entry.iconPath,
                cell.icon,
                if (entry.terminal) R.drawable.ic_terminal_fallback else R.drawable.ic_app_fallback,
            )
        }
    }

    private fun launchTop() {
        val top = filteredEntries.firstOrNull() ?: return
        launchEntry(top)
    }

    /**
     * Fire-and-forget launch via [EntryLauncher]; failures surface from
     * there ([LaunchErrorActivity]). Search is cleared and the IME dropped:
     * the app's window (or the terminal) comes forward, and this pane
     * is what the user returns to.
     */
    private fun launchEntry(entry: LauncherEntry, newWindow: Boolean = false, inBrowser: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchMs < LAUNCH_DEBOUNCE_MS) return
        lastLaunchMs = now
        clearSearch()
        EntryLauncher.launch(activity.applicationContext, installation, entry, newWindow, inBrowser = inBrowser)
    }

    internal companion object {
        /** Square icon edge in dp, about a phone launcher's. */
        const val ICON_SIZE_DP = 52f

        /** Columns: as many [CELL_MIN_WIDTH_DP] cells as fit, at least [MIN_COLUMNS]. */
        const val CELL_MIN_WIDTH_DP = 88
        const val MIN_COLUMNS = 3

        /** Grid bottom padding: FAB (56) + its margins (16 + 16). */
        private const val BOTTOM_CLEARANCE_DP = 88

        private const val LAUNCH_DEBOUNCE_MS = 500L

        /** Where packages, the app installer and the user put apps. */
        private val APP_DIRS =
            listOf("usr/share/applications", "usr/local/share/applications", "root/.local/share/applications")

        /** A package brings several files. */
        private const val RESCAN_DELAY_MS = 1000L
    }
}
