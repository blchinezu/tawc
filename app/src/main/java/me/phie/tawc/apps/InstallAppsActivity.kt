package me.phie.tawc.apps

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.MainActivity
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.IconShape
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tonalButton

/**
 * Install apps (notes/app-installer.md): the catalog's apps that fit
 * this distro and aren't installed yet, grouped by category, each with
 * a checkbox. Install opens a terminal tab running the chosen scripts
 * ([AppCatalog.command]), so the user can answer anything they ask.
 * Apps the chosen ones need (fonts) are ticked and locked. After a new
 * install it opens once by itself ([EXTRA_FIRST_RUN]), with Skip.
 */
class InstallAppsActivity : TawcActivity() {

    private lateinit var installId: String
    private lateinit var family: String
    private lateinit var distroKey: String
    private lateinit var list: LinearLayout
    private lateinit var installButton: MaterialButton

    private var apps: List<CatalogApp> = emptyList()
    private val selected = LinkedHashSet<String>()
    private val rows = HashMap<String, Row>()

    private class Row(val check: CheckBox, val detail: TextView, val baseDetail: CharSequence)

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        val inst = id?.let { InstallationStore(this).load(it) }
        val fam = inst?.let { DistroRegistry.forInstallation(it)?.appFamily }
        if (inst == null || fam == null || inst.state != Installation.State.READY) {
            finish()
            return
        }
        installId = inst.id
        family = fam
        distroKey = inst.distro
        savedInstanceState?.getStringArrayList(STATE_SELECTED)?.let { selected += it }

        val scaffold = buildChildScreen(getString(R.string.install_apps_title))
        scaffold.toolbar.subtitle = DistroRegistry.displayLabel(inst)
        val content = scaffold.content
        content.setPadding(0, 0, 0, 0)

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(16))
        }
        list.addView(TextView(this).apply {
            text = getString(R.string.install_apps_loading)
            alpha = 0.7f
        })
        content.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        if (intent.getBooleanExtra(EXTRA_FIRST_RUN, false)) {
            bar.addView(tonalButton(getString(R.string.install_apps_skip)) { finish() },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginEnd = dp(8) })
        }
        installButton = primaryButton(getString(R.string.install_apps_install)) { install() }
        installButton.isEnabled = false
        bar.addView(installButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        content.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(scaffold.root)

        lifecycleScope.launch {
            val rootfs = InstallationStore(this@InstallAppsActivity).rootfsDir(installId)
            val offered = withContext(Dispatchers.IO) {
                AppCatalog.load(this@InstallAppsActivity)
                    .filter { it.supports(family, distroKey) && !it.isInstalledIn(rootfs, family) }
            }
            apps = offered
            selected.retainAll(offered.map { it.id }.toSet())
            render()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_SELECTED, ArrayList(selected))
    }

    private fun render() {
        list.removeAllViews()
        rows.clear()
        if (apps.isEmpty()) {
            list.addView(TextView(this).apply {
                text = getString(R.string.install_apps_all_installed)
                textSize = 16f
                alpha = 0.7f
                setPadding(0, dp(24), 0, 0)
            })
            updateState()
            return
        }
        for ((category, group) in apps.groupBy { it.category }) {
            list.addView(TextView(this).apply {
                text = categoryLabel(category)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(getColor(R.color.tawc_accent))
                setPadding(0, dp(16), 0, dp(4))
            })
            for (app in group) list.addView(buildRow(app))
        }
        updateState()
    }

    private fun buildRow(app: CatalogApp): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            isFocusable = true
            setBackgroundResource(android.util.TypedValue().also {
                theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
            }.resourceId)
        }
        val icon = ImageView(this).apply {
            runCatching {
                assets.open("${AppCatalog.ASSET_DIR}/${app.id}/icon.png").use { setImageBitmap(IconShape.round(BitmapFactory.decodeStream(it), dp(40))) }
            }.onFailure { setImageResource(R.drawable.ic_app_fallback) }
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).also { it.marginEnd = dp(16) })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = if (app.tag != null) {
                androidx.core.text.buildSpannedString {
                    append(app.name)
                    append("  ")
                    val start = length
                    append(app.tag)
                    setSpan(android.text.style.RelativeSizeSpan(0.8f), start, length, 0)
                    setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.tawc_accent)), start, length, 0)
                }
            } else {
                app.name
            }
            textSize = 16f
        })
        val base = listOfNotNull(
            app.description.takeIf { it.isNotBlank() },
            app.size[family]?.takeIf { it > 0 }?.let { formatSize(it) },
        ).joinToString(", ")
        val detail = TextView(this).apply {
            text = base
            textSize = 13f
            alpha = 0.7f
        }
        texts.addView(detail)
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val check = CheckBox(this).apply {
            isChecked = app.id in selected
            setOnCheckedChangeListener { _, on ->
                if (updating) return@setOnCheckedChangeListener
                if (on) selected += app.id else selected -= app.id
                updateState()
            }
        }
        row.addView(check, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        row.setOnClickListener { if (check.isEnabled) check.toggle() }
        rows[app.id] = Row(check, detail, base)
        return row
    }

    /** Set while [updateState] ticks boxes itself. */
    private var updating = false

    /** Lock and tick what the selection needs; button text and total. */
    private fun updateState() {
        if (updating) return
        updating = true
        try {
            val pulled = AppCatalog.pulledIn(apps, selected, emptySet())
            for ((id, row) in rows) {
                val by = pulled[id]
                if (by != null) {
                    // Comes along with what needs it; locked until that's unticked.
                    selected -= id
                    row.check.isEnabled = false
                    row.check.isChecked = true
                    row.detail.text = getString(R.string.install_apps_needed_by, by.joinToString(", "))
                } else if (!row.check.isEnabled) {
                    row.check.isEnabled = true
                    row.check.isChecked = false
                    row.detail.text = row.baseDetail
                }
            }
        } finally {
            updating = false
        }
        val ids = AppCatalog.installOrder(apps, selected)
        installButton.isEnabled = ids.isNotEmpty()
        val mb = ids.sumOf { id -> apps.firstOrNull { it.id == id }?.size?.get(family) ?: 0 }
        installButton.text = when {
            ids.isEmpty() -> getString(R.string.install_apps_install)
            mb > 0 -> getString(R.string.install_apps_install_count_size, ids.size, formatSize(mb))
            else -> getString(R.string.install_apps_install_count, ids.size)
        }
    }

    private fun install() {
        val ids = AppCatalog.installOrder(apps, selected)
        if (ids.isEmpty()) return
        installButton.isEnabled = false
        val command = AppCatalog.command(family, ids)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { AppCatalog.syncGuestFiles(this@InstallAppsActivity) }.isSuccess
            }
            if (!ok) {
                installButton.isEnabled = true
                android.widget.Toast.makeText(this@InstallAppsActivity, R.string.install_apps_failed_prepare, android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            AppInstallRuns.prepare(this@InstallAppsActivity, installId)
            startActivity(
                MainActivity.commandIntent(this@InstallAppsActivity, installId, command, getString(R.string.install_apps_title))
                    .putExtra(MainActivity.EXTRA_APPS_RUN, true),
            )
            finish()
        }
    }

    private fun categoryLabel(category: String): String = getString(
        when (category) {
            "browsers" -> R.string.install_apps_cat_browsers
            "office" -> R.string.install_apps_cat_office
            "media" -> R.string.install_apps_cat_media
            "internet" -> R.string.install_apps_cat_internet
            "fonts" -> R.string.install_apps_cat_fonts
            else -> R.string.install_apps_cat_utilities
        },
    )

    private fun formatSize(mb: Int): String =
        if (mb >= 1000) getString(R.string.install_apps_size_gb, mb / 1000.0) else getString(R.string.install_apps_size_mb, mb)

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_FIRST_RUN = "first_run"
        private const val STATE_SELECTED = "selected"

        fun intent(context: Context, installId: String, firstRun: Boolean = false): Intent =
            Intent(context, InstallAppsActivity::class.java)
                .putExtra(EXTRA_ID, installId)
                .putExtra(EXTRA_FIRST_RUN, firstRun)
    }
}
