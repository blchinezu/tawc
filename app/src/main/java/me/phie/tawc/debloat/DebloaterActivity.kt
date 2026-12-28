package me.phie.tawc.debloat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.destructiveButton
import me.phie.tawc.ui.plainIconButton
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.searchPill
import me.phie.tawc.ui.tonalButton
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The Android Debloater tile (notes/debloater.md): this device's Android
 * apps with how safe removing them is, to turn off, remove and bring back.
 * Reading the list needs nothing; the first change connects
 * ([DebloatLink]), which asks to pair once ([Pairing]).
 */
class DebloaterActivity : TawcActivity() {
    private lateinit var inst: Installation
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var search: EditText
    private lateinit var progress: LinearProgressIndicator
    private lateinit var status: TextView
    private lateinit var bar: LinearLayout
    private lateinit var barTitle: TextView
    private lateinit var barButtons: LinearLayout
    private val adapter = AppAdapter()

    private var ratings: Map<String, DebloatList.Entry> = emptyMap()
    private var apps: List<AndroidApp> = emptyList()
    private var back: List<AndroidApp> = emptyList()
    private var loaded = false
    private var filter = AppFilter.ALL
    private val selected = LinkedHashSet<String>()
    private var job: Job? = null

    /** What waits for the connection to be set up. */
    private var pending: Pair<AppAction, List<String>>? = null
    private var setup: AlertDialog? = null
    private var setupBody: LinearLayout? = null
    private var visible = false

    private val log by lazy { DebloatLog.of(this) }
    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()

    /** Apps of the user's own, removed one after the other by Android. */
    private val toRemove = ArrayDeque<String>()
    private val androidRemoves = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { removeNext() }
    private val mayNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { startPairing() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inst = intent.getStringExtra(EXTRA_ID)?.let { InstallationStore(this).load(it) } ?: return finish()
        savedInstanceState?.let { s ->
            s.getStringArrayList(STATE_SELECTED)?.let(selected::addAll)
            filter = AppFilter.entries.getOrElse(s.getInt(STATE_FILTER)) { AppFilter.ALL }
        }
        val scaffold = buildChildScreen(getString(R.string.builtin_debloater))
        scaffold.toolbar.menu.apply {
            add(R.string.debloater_restore_all).setOnMenuItemClickListener { restoreAll(); true }
            add(R.string.debloater_forget).setOnMenuItemClickListener { askForget(); true }
            add(R.string.debloater_about).setOnMenuItemClickListener { showAbout(); true }
        }
        val content = scaffold.content
        content.setPadding(0, 0, 0, 0)

        search = EditText(this).apply {
            background = null
            hint = getString(R.string.debloater_search)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            textSize = 16f
        }
        val clear = plainIconButton(R.drawable.ic_close, getString(R.string.action_clear_search)) { search.setText("") }
        clear.visibility = View.INVISIBLE
        search.doAfterTextChanged {
            clear.visibility = if (it.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
            show(toTop = true)
        }
        content.addView(searchPill(search, clear), lp(MATCH_PARENT, WRAP_CONTENT, dp(16), dp(4), dp(16), dp(4)))
        content.addView(chips(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        progress = LinearProgressIndicator(this).apply { isIndeterminate = true }
        status = TextView(this).apply {
            textSize = 14f
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        content.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        empty = TextView(this).apply {
            text = getString(R.string.debloater_none)
            textSize = 16f
            alpha = 0.7f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(48), dp(16), dp(16))
            visibility = View.GONE
        }
        content.addView(empty, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@DebloaterActivity.adapter
            itemAnimator = null
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
        }
        content.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(getColor(R.color.tawc_card_bg))
            visibility = View.GONE
        }
        bar.addView(plainIconButton(R.drawable.ic_close, getString(R.string.debloater_deselect)) { selected.clear(); selectionChanged(all = true) })
        barTitle = TextView(this).apply { textSize = 15f }
        bar.addView(barTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = dp(8) })
        barButtons = LinearLayout(this).apply { gravity = Gravity.END }
        bar.addView(
            HorizontalScrollView(this).apply {
                isFillViewport = true
                isHorizontalScrollBarEnabled = false
                addView(barButtons)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        content.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(scaffold.root)

        busy(R.string.debloater_loading)
        lifecycleScope.launch { firstLoad() }
        lifecycleScope.launch { Pairing.state.collect(::onPairing) }
        // An app removed or updated elsewhere while this is open.
        lifecycleScope.launch { PackageChanges.of(this@DebloaterActivity).collect { if (job?.isActive != true) refresh(it) } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected))
        outState.putInt(STATE_FILTER, filter.ordinal)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        list.removeCallbacks(closeLink)
        // Back from Android's page with nothing left to do there.
        if (setup?.isShowing == true) fillSetup()
    }

    override fun onStop() {
        super.onStop()
        visible = false
        // Soon: Android freezes a TAWC with nothing to show after 10 s.
        list.postDelayed(closeLink, CLOSE_AFTER_MS)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && ::list.isInitialized) {
            list.removeCallbacks(closeLink)
            Pairing.stop()
            closeNow()
        }
    }

    private val closeLink = Runnable {
        val pairing = Pairing.state.value
        val pairs = pairing != Pairing.State.Off && pairing != Pairing.State.Done && pairing != Pairing.State.Broken
        if (!visible && !pairs && job?.isActive != true) closeNow()
    }

    private fun closeNow() {
        thread(name = "tawc-debloater-close") { DebloatLink.close() }
    }

    // --- The list ---

    private suspend fun firstLoad() {
        val app = applicationContext
        try {
            ratings = withContext(Dispatchers.IO) { DebloatList.cached(app) }.orEmpty()
            reload()
            loaded = true
            done()
            if (!withContext(Dispatchers.IO) { DebloatList.isStale(app) }) return
            if (ratings.isEmpty()) busy(R.string.debloater_downloading)
            withContext(Dispatchers.IO) { DebloatList.download(app) }
            ratings = withContext(Dispatchers.IO) { DebloatList.cached(app) }.orEmpty()
            reload()
            if (job?.isActive != true) done()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "debloater: loading failed", e)
            if (job?.isActive != true) done()
            if (ratings.isEmpty()) {
                status.text = getString(R.string.debloater_no_ratings)
                status.visibility = View.VISIBLE
            }
        }
    }

    private suspend fun reload() {
        val app = applicationContext
        val rated = ratings
        val (all, returned) = withContext(Dispatchers.IO) {
            val all = AndroidApps(app, rated).all()
            all to DebloatLog.cameBack(log.load(), all)
        }
        apps = all
        back = returned
        selected.retainAll(all.mapTo(HashSet()) { it.pkg })
        show()
    }

    /** [pkgs] may be in another state now. */
    private suspend fun refresh(pkgs: Collection<String>) {
        val app = applicationContext
        val rated = ratings
        val (now, entries) = withContext(Dispatchers.IO) {
            val reader = AndroidApps(app, rated)
            pkgs.associateWith(reader::one) to log.load()
        }
        val known = apps.mapTo(HashSet()) { it.pkg }
        apps = apps.mapNotNull { if (it.pkg in now) now[it.pkg] else it } + now.values.filterNotNull().filter { it.pkg !in known }
        apps = apps.sortedWith(AndroidApps.ORDER)
        back = DebloatLog.cameBack(entries, apps)
        selected.removeAll(now.filterValues { it == null }.keys)
        show()
    }

    private fun show(toTop: Boolean = false) {
        val shown = AppFilter.apply(apps, filter, search.text.toString())
        adapter.submit(shown, back.takeIf { filter == AppFilter.ALL && search.text.isBlank() }.orEmpty())
        empty.visibility = if (loaded && shown.isEmpty()) View.VISIBLE else View.GONE
        if (toTop) list.scrollToPosition(0)
        selectionChanged(all = false)
    }

    private fun chips(): View {
        val group = ChipGroup(this).apply {
            isSingleLine = true
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = dp(8)
            setPadding(dp(16), 0, dp(16), 0)
        }
        for (f in AppFilter.entries) {
            group.addView(
                Chip(this).apply {
                    id = View.generateViewId()
                    text = getString(filterName(f))
                    isCheckable = true
                    isCheckedIconVisible = false
                    isChecked = f == filter
                    chipBackgroundColor = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(getColor(R.color.tawc_accent_container), getColor(R.color.tawc_card_bg)),
                    )
                    setOnClickListener {
                        filter = f
                        show(toTop = true)
                    }
                },
            )
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(group)
        }
    }

    private fun filterName(f: AppFilter): Int = when (f) {
        AppFilter.ALL -> R.string.debloater_filter_all
        AppFilter.SAFE -> R.string.debloater_filter_safe
        AppFilter.SYSTEM -> R.string.debloater_filter_system
        AppFilter.OWN -> R.string.debloater_filter_own
        AppFilter.DISABLED -> R.string.debloater_filter_disabled
        AppFilter.REMOVED -> R.string.debloater_filter_removed
    }

    private fun actionName(a: AppAction): Int = when (a) {
        AppAction.DISABLE -> R.string.debloater_disable
        AppAction.ENABLE -> R.string.debloater_enable
        AppAction.UNINSTALL -> R.string.debloater_uninstall
        AppAction.RESTORE -> R.string.debloater_restore
    }

    private fun ratingName(r: AndroidApp.Rating): Int = when (r) {
        AndroidApp.Rating.RECOMMENDED -> R.string.debloater_rating_recommended
        AndroidApp.Rating.ADVANCED -> R.string.debloater_rating_advanced
        AndroidApp.Rating.EXPERT -> R.string.debloater_rating_expert
        AndroidApp.Rating.UNSAFE -> R.string.debloater_rating_unsafe
        AndroidApp.Rating.UNKNOWN -> R.string.debloater_rating_unknown
    }

    private fun ratingColor(r: AndroidApp.Rating): Int = getColor(
        when (r) {
            AndroidApp.Rating.RECOMMENDED -> R.color.tawc_success
            AndroidApp.Rating.ADVANCED -> R.color.tawc_warning
            AndroidApp.Rating.EXPERT, AndroidApp.Rating.UNSAFE -> R.color.tawc_danger_text
            AndroidApp.Rating.UNKNOWN -> R.color.tawc_on_tonal
        },
    )

    private fun chosen(): List<AndroidApp> = apps.filter { it.pkg in selected }

    private fun toggle(app: AndroidApp) {
        if (!selected.remove(app.pkg)) selected += app.pkg
        selectionChanged(all = false)
    }

    /** [all]: every tick may have changed, not just the one tapped. */
    private fun selectionChanged(all: Boolean) {
        if (all) adapter.notifyDataSetChanged()
        val chosen = chosen()
        val idle = job?.isActive != true
        bar.visibility = if (chosen.isEmpty() || !idle) View.GONE else View.VISIBLE
        barTitle.text = chosen.size.toString()
        barTitle.contentDescription = resources.getQuantityString(R.plurals.debloater_selected, chosen.size, chosen.size)
        barButtons.removeAllViews()
        for (a in AppAction.offered(chosen)) barButtons.addView(button(a) { ask(a, chosen.filter(a::fits)) }, buttonLp())
    }

    private fun buttonLp() = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginStart = dp(8) }

    private fun button(a: AppAction, run: () -> Unit) = when (a) {
        AppAction.DISABLE -> primaryButton(getString(actionName(a)), run)
        AppAction.UNINSTALL -> destructiveButton(getString(actionName(a)), run)
        else -> tonalButton(getString(actionName(a)), run)
    }

    private fun lp(w: Int, h: Int, l: Int, t: Int, r: Int, b: Int) =
        LinearLayout.LayoutParams(w, h).also { it.setMargins(l, t, r, b) }

    private fun busy(text: Int, vararg args: Any) {
        progress.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        status.text = getString(text, *args)
    }

    private fun done() {
        progress.visibility = View.GONE
        status.visibility = View.GONE
    }

    // --- One app ---

    /** Else it stays up over Android's page, on what is to be tapped there. */
    private fun hideKeyboard() {
        search.clearFocus()
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    private fun showApp(app: AndroidApp) {
        hideKeyboard()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun line(text: CharSequence, size: Float = 14f, color: Int? = null, faint: Boolean = false, bold: Boolean = false) =
            col.addView(
                TextView(this).apply {
                    this.text = text
                    textSize = size
                    color?.let(::setTextColor)
                    if (faint) alpha = 0.7f
                    if (bold) setTypeface(typeface, Typeface.BOLD)
                    setTextIsSelectable(true)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = dp(6) },
            )
        line(listOf(app.pkg, app.version).filter { it.isNotEmpty() }.joinToString("\n"), 13f, faint = true)
        line(stateText(app), bold = true)
        if (app.system) line(getString(ratingName(app.rating)), color = ratingColor(app.rating), bold = true)
        if (app.description.isNotEmpty()) line(app.description)
        if (app.neededBy.isNotEmpty()) line(getString(R.string.debloater_needed_by, app.neededBy.joinToString(", ")))
        app.kept?.let { line(getString(keptText(it)), color = getColor(R.color.tawc_warning)) }

        val foot = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(24), dp(16))
        }
        // Wraps where a phone or a large font leaves too little room.
        val buttons = ChipGroup(this).apply {
            chipSpacingHorizontal = dp(8)
            chipSpacingVertical = dp(8)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(context).apply { addView(col) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(foot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(app.label)
            .setIcon(Icons.of(this, app.pkg))
            .setView(body)
            .create()
        foot.addView(
            plainIconButton(R.drawable.ic_info, getString(R.string.debloater_app_info)) {
                dialog.dismiss()
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.pkg, null)))
            },
        )
        foot.addView(
            LinearLayout(this).apply {
                gravity = Gravity.END
                addView(buttons, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        if (job?.isActive != true) {
            for (a in AppAction.offered(listOf(app))) {
                buttons.addView(button(a) { dialog.dismiss(); ask(a, listOf(app)) }, ViewGroup.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
        }
        dialog.show()
    }

    private fun stateText(app: AndroidApp): String = getString(
        when (app.state) {
            AndroidApp.State.DISABLED -> R.string.debloater_state_disabled
            AndroidApp.State.REMOVED -> R.string.debloater_state_removed
            AndroidApp.State.ON -> if (app.system) R.string.debloater_state_system else R.string.debloater_state_own
        },
    )

    private fun keptText(k: AndroidApp.Kept): Int = when (k) {
        AndroidApp.Kept.TAWC -> R.string.debloater_kept_tawc
        AndroidApp.Kept.HOME -> R.string.debloater_kept_home
        AndroidApp.Kept.KEYBOARD -> R.string.debloater_kept_keyboard
        AndroidApp.Kept.ANDROID -> R.string.debloater_kept_android
    }

    // --- Changing ---

    private fun ask(action: AppAction, which: List<AndroidApp>) {
        if (which.isEmpty()) return
        hideKeyboard()
        // Android asks for each itself.
        if (byAndroid(action, which)) return perform(action, which)
        val warning = Warning.of(action, which) ?: return perform(action, which)
        val gone = if (which.all { it.system }) R.string.debloater_warn_uninstall else R.string.debloater_warn_uninstall_own
        val text = StringBuilder(
            getString(
                when (warning) {
                    Warning.UNSAFE -> R.string.debloater_warn_unsafe
                    Warning.EXPERT -> R.string.debloater_warn_expert
                    Warning.ADVANCED -> R.string.debloater_warn_advanced
                    Warning.UNKNOWN -> R.string.debloater_warn_unknown
                    Warning.UNINSTALL -> gone
                },
            ),
        )
        if (action == AppAction.UNINSTALL && warning != Warning.UNINSTALL) text.append("\n\n").append(getString(gone))
        // One app: its name is in the title already.
        if (which.size > 1) {
            text.append("\n\n").append(
                names(which.sortedByDescending { it.risk }) {
                    if (it.risk > 0) getString(R.string.debloater_name_rated, it.label, getString(ratingName(it.rating))) else it.label
                },
            )
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(
                if (which.size == 1) getString(R.string.debloater_ask_one, getString(actionName(action)), which[0].label)
                else getString(R.string.debloater_ask_many, getString(actionName(action)), which.size),
            )
            .setMessage(text)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(actionName(action)) { _, _ -> perform(action, which) }
            .show()
    }

    private fun names(which: List<AndroidApp>, name: (AndroidApp) -> String = { it.label }): String {
        val some = which.take(MOST_NAMES).joinToString("\n", transform = name)
        return if (which.size > MOST_NAMES) some + "\n" + getString(R.string.debloater_and_more, which.size - MOST_NAMES) else some
    }

    /** Without a pairing Android's own uninstaller removes the user's apps. */
    private fun byAndroid(action: AppAction, which: List<AndroidApp>): Boolean =
        action == AppAction.UNINSTALL && which.none { it.system } && !DebloatLink.isPaired(inst.id)

    private fun perform(action: AppAction, which: List<AndroidApp>) {
        if (job?.isActive == true) return
        if (byAndroid(action, which)) {
            toRemove.clear()
            toRemove.addAll(which.map { it.pkg })
            return removeNext()
        }
        job = lifecycleScope.launch {
            val failed = ArrayList<Pair<AndroidApp, String>>()
            var problem: Exception? = null
            try {
                busy(R.string.debloater_step_connecting)
                selectionChanged(all = false)
                val connect = { DebloatLink.connect(inst) { step -> runOnUiThread { if (job?.isActive == true) busy(step) } } }
                withContext(Dispatchers.IO) { connect() }
                // Android drops it when the Wi-Fi changes access point: once more, as doing a thing twice does no harm.
                val change = { app: AndroidApp ->
                    try {
                        DebloatLink.change(app, action)
                    } catch (e: DebloatLink.Problem) {
                        connect()
                        DebloatLink.change(app, action)
                    }
                }
                for ((i, app) in which.withIndex()) {
                    busy(R.string.debloater_step_change, getString(actionName(action)), app.label, i + 1, which.size)
                    val error = withContext(Dispatchers.IO) {
                        val now = { AndroidApps(applicationContext, ratings).one(app.pkg)?.state ?: AndroidApp.State.REMOVED }
                        (change(app) ?: if (action.worked(now())) null else getString(R.string.debloater_no_effect))
                            .also { if (it == null) log.note(app, action) }
                    }
                    if (error != null) failed += app to error
                    refresh(listOf(app.pkg))
                    if (error == null) selected -= app.pkg
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e
            }
            done()
            job = null
            selectionChanged(all = true)
            finished(action, which, failed, problem)
            if (!visible) list.postDelayed(closeLink, CLOSE_AFTER_MS)
        }
    }

    private fun finished(action: AppAction, which: List<AndroidApp>, failed: List<Pair<AndroidApp, String>>, problem: Exception?) {
        when (problem) {
            null -> Unit
            is DebloatLink.PairingNeeded, is DebloatLink.SwitchNeeded -> {
                pending = action to which.map { it.pkg }
                return showSetup()
            }
            is DebloatLink.Problem -> return tell(getString(problem.text), problem.detail)
            else -> {
                Log.w(TAG, "debloater: ${action.verb} failed", problem)
                return tell(getString(R.string.debloater_no_connection), problem.message.orEmpty())
            }
        }
        if (failed.isEmpty()) {
            val n = which.size
            val text = when (action) {
                AppAction.DISABLE -> R.plurals.debloater_done_disabled
                AppAction.ENABLE -> R.plurals.debloater_done_enabled
                AppAction.UNINSTALL -> R.plurals.debloater_done_uninstalled
                AppAction.RESTORE -> R.plurals.debloater_done_restored
            }
            Toast.makeText(this, resources.getQuantityString(text, n, n), Toast.LENGTH_SHORT).show()
            return
        }
        val other = if (action == AppAction.DISABLE) AppAction.UNINSTALL else if (action == AppAction.UNINSTALL) AppAction.DISABLE else null
        val apps = failed.map { it.first }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.debloater_refused_title)
            .setMessage(failed.joinToString("\n\n") { (a, why) -> "${a.label}\n$why" })
            .setPositiveButton(android.R.string.ok, null)
        // Samsung refuses to disable some of its apps, others refuse to remove them.
        if (other != null && apps.all(other::fits)) dialog.setNeutralButton(actionName(other)) { _, _ -> ask(other, apps) }
        dialog.show()
    }

    private fun tell(text: String, detail: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.builtin_debloater)
            .setMessage(if (detail.isBlank()) text else "$text\n\n${detail.trim()}")
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun removeNext() {
        val pkg = toRemove.removeFirstOrNull() ?: return
        @Suppress("DEPRECATION")
        val i = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", pkg, null)).putExtra(Intent.EXTRA_RETURN_RESULT, true)
        runCatching { androidRemoves.launch(i) }.onFailure { Log.w(TAG, "debloater: Android can't uninstall $pkg", it) }
    }

    private fun restoreAll() {
        val off = back.map { it.pkg }.toSet()
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) { log.load() }
            val which = apps.filter { it.pkg in entries && it.pkg !in off && it.state != AndroidApp.State.ON }
            if (which.isEmpty()) return@launch tell(getString(R.string.debloater_restore_none), "")
            MaterialAlertDialogBuilder(this@DebloaterActivity)
                .setTitle(resources.getQuantityString(R.plurals.debloater_restore_ask, which.size, which.size))
                .setMessage(names(which))
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.debloater_restore) { _, _ -> undo(which) }
                .show()
        }
    }

    /** Removed ones come back, disabled ones run again. */
    private fun undo(which: List<AndroidApp>) {
        val (removed, disabled) = which.partition { it.state == AndroidApp.State.REMOVED }
        lifecycleScope.launch {
            if (removed.isNotEmpty()) {
                perform(AppAction.RESTORE, removed)
                job?.join()
            }
            if (disabled.isNotEmpty() && setup?.isShowing != true) perform(AppAction.ENABLE, disabled)
        }
    }

    /** Apps an update brought back: once more what the user had done. */
    private fun redo() {
        val which = back
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) { log.load() }
            for ((action, group) in which.groupBy { entries[it.pkg]?.action ?: AppAction.DISABLE }) {
                perform(action, group)
                job?.join()
                if (setup?.isShowing == true) return@launch
            }
        }
    }

    private fun leaveBack() {
        val pkgs = back.map { it.pkg }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { log.forget(pkgs) }
            back = emptyList()
            show()
        }
    }

    // --- Setting up the connection ---

    private fun showSetup() {
        if (setup?.isShowing != true) {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(12), dp(24), 0)
            }
            setupBody = body
            setup = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.debloater_setup_title)
                .setView(ScrollView(this).apply { addView(body) })
                .setNegativeButton(R.string.action_cancel) { _, _ ->
                    pending = null
                    Pairing.stop()
                }
                .setCancelable(false)
                .show()
        }
        fillSetup()
    }

    private fun fillSetup() {
        val col = setupBody ?: return
        col.removeAllViews()
        fun line(text: Int, faint: Boolean = false) = col.addView(
            TextView(this).apply {
                setText(text)
                textSize = if (faint) 13f else 15f
                if (faint) alpha = 0.7f
            },
            lp(MATCH_PARENT, WRAP_CONTENT, 0, if (faint) dp(12) else 0, 0, dp(12)),
        )
        when {
            WirelessDebugging.developerOptions(this) == false -> {
                line(R.string.debloater_setup_developer)
                col.addView(primaryButton(getString(R.string.debloater_setup_open_about)) { WirelessDebugging.openAbout(this) })
            }
            // Paired, but Android didn't let TAWC have the switch.
            DebloatLink.isPaired(inst.id) -> {
                line(R.string.debloater_setup_switch)
                col.addView(primaryButton(getString(R.string.debloater_setup_open)) { WirelessDebugging.open(this) })
                col.addView(
                    tonalButton(getString(R.string.debloater_setup_go_on)) { endSetup(); goOn() },
                    lp(WRAP_CONTENT, WRAP_CONTENT, 0, dp(8), 0, 0),
                )
            }
            else -> {
                line(R.string.debloater_setup_why)
                line(R.string.debloater_setup_steps)
                col.addView(primaryButton(getString(R.string.debloater_setup_open)) { askNotify() })
                if (Pairing.state.value is Pairing.State.Ready) codeField(col)
                if (WirelessDebugging.developerOptions(this) == null) {
                    line(R.string.debloater_setup_developer_maybe, faint = true)
                    col.addView(tonalButton(getString(R.string.debloater_setup_open_about)) { WirelessDebugging.openAbout(this) })
                }
                line(R.string.debloater_setup_keeps, faint = true)
            }
        }
    }

    private fun endSetup() {
        Pairing.stop()
        setup?.dismiss()
        setup = null
        setupBody = null
    }

    /** With TAWC beside Android's page the code can go in here as well. */
    private fun codeField(col: LinearLayout) {
        val field = EditText(this).apply {
            hint = getString(R.string.debloater_pair_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setOnEditorActionListener { v, _, _ -> Pairing.submit(this@DebloaterActivity, v.text.toString()); true }
        }
        col.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(tonalButton(getString(R.string.debloater_pair_type)) { Pairing.submit(this, field.text.toString()) })
    }

    /** The code goes into a notification, so those must be allowed. */
    private fun askNotify() {
        val needed = Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needed) mayNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else startPairing()
    }

    private fun startPairing() {
        Pairing.start(this, inst, taskId)
        if (!WirelessDebugging.open(this)) tell(getString(R.string.debloater_no_settings), "")
    }

    private fun onPairing(state: Pairing.State) {
        when (state) {
            // Broken: going on says what is wrong.
            Pairing.State.Done, Pairing.State.Broken -> {
                endSetup()
                goOn()
            }
            is Pairing.State.Ready -> if (setup?.isShowing == true) fillSetup()
            else -> Unit
        }
    }

    /** What the setup interrupted. */
    private fun goOn() {
        val (action, pkgs) = pending ?: return
        pending = null
        perform(action, apps.filter { it.pkg in pkgs && action.fits(it) })
    }

    private fun askForget() {
        if (!DebloatLink.isPaired(inst.id)) return tell(getString(R.string.debloater_not_paired), "")
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.debloater_forget)
            .setMessage(R.string.debloater_forget_text)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.debloater_forget_yes) { _, _ ->
                forget()
            }
            .show()
    }

    private fun forget() {
        if (job?.isActive == true) return
        job = lifecycleScope.launch {
            busy(R.string.debloater_step_connecting)
            selectionChanged(all = false)
            val gone = withContext(Dispatchers.IO) { DebloatLink.forget(inst) }
            done()
            job = null
            selectionChanged(all = true)
            if (gone) Toast.makeText(this@DebloaterActivity, R.string.debloater_forgotten, Toast.LENGTH_SHORT).show()
            else tell(getString(R.string.debloater_forgotten), getString(R.string.debloater_entry_left))
        }
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.debloater_about)
            .setMessage(R.string.debloater_about_text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // --- Rows ---

    private object Icons {
        private val cache = LruCache<String, Drawable.ConstantState>(400)
        val loader = Executors.newFixedThreadPool(2) { Thread(it, "tawc-debloater-icons").apply { isDaemon = true } }.asCoroutineDispatcher()

        fun cached(context: Context, pkg: String): Drawable? = cache.get(pkg)?.newDrawable(context.resources)

        /** Blocking. */
        fun of(context: Context, pkg: String): Drawable? = cached(context, pkg) ?: runCatching {
            val pm = context.packageManager
            pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES).loadIcon(pm)
        }.getOrNull()?.also { d -> d.constantState?.let { cache.put(pkg, it) } }
    }

    private class Row(val root: LinearLayout, val icon: ImageView, val name: TextView, val pkg: TextView, val detail: TextView, val check: CheckBox) :
        RecyclerView.ViewHolder(root) {
        var loading: Job? = null
    }

    private class Head(val root: LinearLayout, val text: TextView) : RecyclerView.ViewHolder(root)

    private inner class AppAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var shown: List<AndroidApp> = emptyList()
        private var returned: List<AndroidApp> = emptyList()
        private val offset get() = if (returned.isEmpty()) 0 else 1

        fun submit(apps: List<AndroidApp>, back: List<AndroidApp>) {
            val sameRows = apps.size == shown.size && back.isEmpty() == returned.isEmpty() && apps.indices.all { apps[it].pkg == shown[it].pkg }
            val old = shown
            shown = apps
            returned = back
            if (!sameRows) return notifyDataSetChanged()
            // Only what differs, so nothing flickers while many are changed.
            for (i in apps.indices) if (apps[i] != old[i]) notifyItemChanged(i + offset)
            if (offset == 1) notifyItemChanged(0)
        }

        override fun getItemCount() = shown.size + offset
        override fun getItemViewType(position: Int) = if (position < offset) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 1) return head()
            val root = LinearLayout(this@DebloaterActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(8), dp(8))
                isClickable = true
                isFocusable = true
                setBackgroundResource(
                    android.util.TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId,
                )
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            val icon = ImageView(root.context)
            root.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).also { it.marginEnd = dp(16) })
            val texts = LinearLayout(root.context).apply { orientation = LinearLayout.VERTICAL }
            fun text(size: Float, faint: Boolean) = TextView(root.context).apply {
                textSize = size
                if (faint) alpha = 0.7f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                texts.addView(this)
            }
            val name = text(16f, faint = false)
            val pkg = text(12.5f, faint = true)
            val detail = text(13f, faint = false)
            root.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val check = CheckBox(root.context)
            root.addView(check, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            return Row(root, icon, name, pkg, detail, check)
        }

        private fun head(): Head {
            val root = LinearLayout(this@DebloaterActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setBackgroundColor(getColor(R.color.tawc_card_bg))
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            val text = TextView(root.context).apply { textSize = 15f }
            root.addView(text)
            val buttons = LinearLayout(root.context).apply { gravity = Gravity.END }
            buttons.addView(tonalButton(getString(R.string.debloater_back_leave)) { leaveBack() }, buttonLp())
            buttons.addView(primaryButton(getString(R.string.debloater_back_redo)) { redo() }, buttonLp())
            root.addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(8) })
            return Head(root, text)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is Head) {
                holder.text.text = resources.getQuantityString(
                    R.plurals.debloater_back, returned.size, returned.size, returned.take(5).joinToString(", ") { it.label },
                )
                return
            }
            val row = holder as Row
            val app = shown[position - offset]
            row.name.text = app.label
            row.pkg.text = app.pkg
            row.pkg.visibility = if (app.pkg == app.label) View.GONE else View.VISIBLE
            row.detail.text = detail(app)
            row.detail.setTextColor(if (app.system && app.state == AndroidApp.State.ON) ratingColor(app.rating) else row.name.currentTextColor)
            row.icon.alpha = if (app.state == AndroidApp.State.ON) 1f else 0.4f
            row.name.alpha = if (app.state == AndroidApp.State.ON) 1f else 0.6f
            row.check.setOnCheckedChangeListener(null)
            row.check.isChecked = app.pkg in selected
            row.check.visibility = if (app.kept == null) View.VISIBLE else View.INVISIBLE
            row.check.contentDescription = app.label
            row.check.setOnCheckedChangeListener { _, _ -> toggle(app) }
            row.root.setOnClickListener { showApp(app) }
            row.root.setOnLongClickListener { if (app.kept == null) row.check.toggle(); true }
            row.loading?.cancel()
            val icon = Icons.cached(this@DebloaterActivity, app.pkg)
            row.icon.setImageDrawable(icon)
            if (icon == null) {
                row.loading = lifecycleScope.launch {
                    row.icon.setImageDrawable(withContext(Icons.loader) { Icons.of(this@DebloaterActivity, app.pkg) })
                }
            }
        }

        private fun detail(app: AndroidApp): String {
            val state = when (app.state) {
                AndroidApp.State.DISABLED -> getString(R.string.debloater_disabled)
                AndroidApp.State.REMOVED -> getString(R.string.debloater_removed)
                AndroidApp.State.ON -> null
            }
            val kind = if (app.system) getString(ratingName(app.rating)) else getString(R.string.debloater_own)
            return listOfNotNull(state, kind).joinToString(", ")
        }
    }

    companion object {
        private const val TAG = "tawc"
        private const val EXTRA_ID = "id"
        private const val STATE_SELECTED = "selected"
        private const val STATE_FILTER = "filter"
        private const val CLOSE_AFTER_MS = 4_000L
        private const val MOST_NAMES = 30

        fun intent(context: Context, installId: String): Intent =
            Intent(context, DebloaterActivity::class.java).putExtra(EXTRA_ID, installId)
    }
}
