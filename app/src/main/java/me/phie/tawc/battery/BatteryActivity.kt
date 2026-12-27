package me.phie.tawc.battery

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.GuiScale
import me.phie.tawc.R
import me.phie.tawc.RefreshRate
import me.phie.tawc.Screen
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.ratesMhz
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.ChoiceDropdown.Item
import me.phie.tawc.ui.GuiScaleSlider
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.verticalLp
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Battery and display choices of a distro, or of one of its apps, where every
 * choice can also be left to the distro (notes/battery.md). Each pick is
 * saved at once and applies to running apps.
 */
class BatteryActivity : TawcActivity() {
    private val store by lazy { InstallationStore(this) }
    private var installId = ""
    /** Null: the distro's own choices. */
    private var entryId: String? = null
    private var settings = BatterySettings()
    /** What applies where nothing is chosen. */
    private var defaults = BatteryRules()
    private var display = DisplaySettings()
    private var displayDefaults = WindowScale.DEFAULT
    private lateinit var form: LinearLayout
    private var distro = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installId = intent.getStringExtra(EXTRA_ID).orEmpty()
        entryId = intent.getStringExtra(EXTRA_ENTRY)
        val scaffold = buildChildScreen(getString(R.string.battery_title))
        form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scaffold.content.addView(
            ScrollView(this).apply { addView(form) },
            LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
        )
        setContentView(scaffold.root)
        lifecycleScope.launch {
            val inst = withContext(Dispatchers.IO) { store.load(installId) } ?: return@launch finish()
            val entry = entryId
            if (entry == null) {
                settings = inst.battery ?: BatterySettings()
                display = inst.display ?: DisplaySettings()
            } else {
                val fields = withContext(Dispatchers.IO) { LauncherStore(applicationContext).load(installId)?.fields(entry) }
                settings = fields?.battery ?: BatterySettings()
                defaults = BatteryRules.of(inst.battery)
                display = fields?.display ?: DisplaySettings()
                displayDefaults = WindowScale.of(inst.display)
            }
            distro = DistroRegistry.displayLabel(inst)
            build()
        }
    }

    private fun build() {
        form.removeAllViews()
        val intro = if (entryId == null) {
            getString(R.string.battery_intro_distro, distro)
        } else {
            getString(R.string.battery_intro_app, intent.getStringExtra(EXTRA_NAME).orEmpty())
        }
        text(intro)
        val normal = Item(PowerMode.NORMAL, getString(R.string.battery_normal), getString(R.string.battery_normal_detail))
        val sliced = Item(PowerMode.THROTTLED, getString(R.string.battery_throttled), getString(R.string.battery_throttled_back_detail))
        val pause = Item(PowerMode.PAUSE, getString(R.string.battery_pause), getString(R.string.battery_pause_detail))
        choice(
            R.string.battery_foreground,
            listOf(normal, Item(PowerMode.THROTTLED, getString(R.string.battery_throttled), getString(R.string.battery_throttled_front_detail))),
            settings.foreground, defaults.foreground,
        ) { settings.copy(foreground = it) }
        choice(R.string.battery_background, listOf(normal, sliced, pause), settings.background, defaults.background) {
            // The choices below depend on it.
            form.post(::build)
            settings.copy(background = it)
        }
        choice(
            R.string.battery_after_minutes,
            (MINUTES + listOfNotNull(settings.afterMinutes, defaults.afterMinutes)).distinct().sorted()
                .map { Item(it, resources.getQuantityString(R.plurals.battery_minutes, it, it)) },
            settings.afterMinutes, defaults.afterMinutes,
        ) { settings.copy(afterMinutes = it) }
        val background = settings.background ?: defaults.background
        fun stricter(mode: PowerMode) = mode == PowerMode.NORMAL || mode > background
        choice(
            R.string.battery_after,
            listOf(
                Item(PowerMode.NORMAL, getString(R.string.battery_no_change), getString(R.string.battery_no_change_detail)),
                sliced, pause,
                Item(PowerMode.CLOSE, getString(R.string.battery_close), getString(R.string.battery_close_detail)),
            ).filter { stricter(it.value) },
            // A stored one that is lighter now means no change.
            settings.after?.let { if (stricter(it)) it else PowerMode.NORMAL },
            if (stricter(defaults.after)) defaults.after else PowerMode.NORMAL,
        ) { settings.copy(after = it) }
        fun onOff(on: Int, off: Int) = listOf(
            Item(false, getString(R.string.battery_off), getString(off)),
            Item(true, getString(R.string.battery_on), getString(on)),
        )
        choice(
            R.string.battery_force_close, onOff(R.string.battery_force_on_detail, R.string.battery_force_off_detail),
            settings.forceClose, defaults.forceClose,
        ) { settings.copy(forceClose = it) }
        choice(
            R.string.battery_only_on_battery, onOff(R.string.battery_only_on_detail, R.string.battery_only_off_detail),
            settings.onlyOnBattery, defaults.onlyOnBattery,
        ) { settings.copy(onlyOnBattery = it) }
        text(getString(R.string.battery_left_alone))

        val fullSize = (displayDefaults.resolution * 100).roundToInt()
        fun percent(value: Int) = getString(R.string.display_percent, value)
        slider(
            R.string.display_resolution, DisplaySettings.RESOLUTIONS, display.resolution, fullSize, ::percent,
            // For a distro there is nothing to follow.
            if (entryId == null) null else getString(R.string.battery_default, percent(fullSize)),
        ) { display.copy(resolution = it?.takeUnless { entryId == null && it == fullSize }) }
        text(getString(R.string.display_resolution_detail))
        minRate()
        guiScale(R.string.gui_scale_main, display.guiScale, { displayDefaults.gui ?: Settings.guiScale }, { Screens.main() }) {
            display.copy(guiScale = it)
        }
        guiScale(
            R.string.gui_scale_external, display.externalGuiScale,
            { displayDefaults.externalGui ?: Settings.externalGuiScale }, { Screens.external() },
        ) { display.copy(externalGuiScale = it) }
        text(getString(R.string.display_gui_scale_detail))
        dropdown(
            R.string.display_blur_recents, onOff(R.string.display_blur_recents_on_detail, R.string.display_blur_recents_off_detail),
            display.blurRecents, displayDefaults.blurRecents,
        ) { saveDisplay(display.copy(blurRecents = it)) }
        text(getString(if (entryId == null) R.string.display_blur_recents_detail_distro else R.string.display_blur_recents_detail))
    }

    /** [above]: what applies without a choice here. */
    private fun guiScale(title: Int, chosen: Float?, above: () -> Float?, screen: () -> Screen?, change: (Float?) -> DisplaySettings) {
        val follow = if (entryId == null) R.string.display_app_wide else R.string.battery_default
        val automatic = { screen()?.automatic }
        val slider = GuiScaleSlider(
            this, title, chosen, GuiScaleSlider.Inherited(follow) { GuiScale.resolve(automatic(), above()) }, automatic,
        ) { saveDisplay(change(it)) }
        slider.label.textSize = 14f
        form.addView(slider.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** The rates are the display's own. Without a choice of them, or where
     *  TAWC can't ask for one, there is nothing to set. */
    private fun minRate() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val rates = (this as Context).display?.ratesMhz().orEmpty().map(RefreshRate::hz).distinct().sorted()
        if (rates.size < 2) return
        // One chosen on another display.
        fun here(hz: Int) = rates.firstOrNull { it >= hz } ?: rates.last()
        fun name(hz: Int) = getString(R.string.display_hz, hz)
        val default = here(displayDefaults.minRate)
        slider(
            R.string.display_min_rate, rates, display.minRate?.let(::here), default, ::name,
            if (entryId == null) null else getString(R.string.battery_default, name(default)),
        ) { display.copy(minRate = it?.takeUnless { entryId == null && it == default }) }
        text(getString(if (entryId == null) R.string.display_min_rate_detail_distro else R.string.display_min_rate_detail))
    }

    /** A slider over [values], with a checkbox [follow] that leaves the
     *  choice (null) to [default]. */
    private fun <T : Any> slider(
        title: Int,
        values: List<T>,
        chosen: T?,
        default: T,
        format: (T) -> String,
        follow: String?,
        change: (T?) -> DisplaySettings,
    ) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val label = TextView(this).apply { textSize = 14f }
        val bar = SeekBar(this).apply { max = values.lastIndex }
        val box = follow?.let { CheckBox(this).apply { text = it } }
        fun show(value: T) {
            label.text = getString(title, format(value))
            bar.progress = values.indexOf(value).coerceAtLeast(0)
        }
        show(chosen ?: default)
        box?.isChecked = chosen == null
        var dragging = false
        fun pick() = saveDisplay(change(values[bar.progress]))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                label.text = getString(title, format(values[progress]))
                if (!fromUser) return
                box?.isChecked = false
                // Keys and accessibility services move it without a drag.
                if (!dragging) pick()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                dragging = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                dragging = false
                if (box?.isChecked != true) pick()
            }
        })
        // Not a checked-change listener: that also hears the slider.
        box?.setOnClickListener {
            if (box.isChecked) {
                show(default)
                saveDisplay(change(null))
            } else {
                pick()
            }
        }
        form.addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        form.addView(bar, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = if (box == null) pad / 2 else 0))
        box?.let { form.addView(it, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
    }

    private fun text(text: String) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        form.addView(
            TextView(this).apply {
                this.text = text
                textSize = 13f
                alpha = 0.7f
            },
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
    }

    /** One setting. An app gets "Distro default" on top; a distro shows the
     *  built-in default as chosen. */
    private fun <T : Any> choice(
        title: Int,
        items: List<Item<T>>,
        chosen: T?,
        default: T,
        change: (T?) -> BatterySettings,
    ) = dropdown(title, items, chosen, default) { save(change(it)) }

    private fun <T : Any> dropdown(title: Int, items: List<Item<T>>, chosen: T?, default: T, pick: (T?) -> Unit) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        form.addView(
            TextView(this).apply {
                text = getString(title)
                textSize = 14f
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        val all = ArrayList<Item<T?>>()
        if (entryId != null) {
            val name = items.firstOrNull { it.value == default }?.name.orEmpty()
            all += Item(null, getString(R.string.battery_default, name))
        }
        for (i in items) all += Item(i.value, i.name, i.detail)
        val dropdown = ChoiceDropdown<T?>(this, all, chosen ?: default.takeIf { entryId == null }) {
            // A distro's default is no choice: it follows a new one.
            pick(it.takeUnless { entryId == null && it == default })
        }
        form.addView(dropdown.view, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad))
    }

    private fun save(new: BatterySettings) {
        settings = new
        val stored = new.takeUnless { it.isEmpty }
        store("battery", stored, { it.copy(battery = stored) }) { AppPower.settingsChanged() }
    }

    private fun saveDisplay(new: DisplaySettings) {
        if (new == display) return
        display = new
        val stored = new.takeUnless { it.isEmpty }
        store("display", stored, { it.copy(display = stored) }) { WindowScale.changes.update { it + 1 } }
    }

    /** Write a distro's choices with [change], or an app's as [field]. */
    private fun store(field: String, value: Any?, change: (Installation) -> Installation, saved: () -> Unit) {
        val context = applicationContext
        val (id, entry) = installId to entryId
        // Not in this screen's scope: it may close right after a pick.
        saver.execute {
            val ok = runCatching {
                if (entry == null) {
                    InstallationStore(context).update(id) { inst ->
                        val steady = inst.state == Installation.State.READY || inst.state == Installation.State.FAILED
                        if (steady) change(inst) else null
                    }
                } else {
                    LauncherStore(context).update(id) { s, _ -> s.withField(entry, field, value) }
                }
            }.getOrNull() != null
            saved()
            if (!ok) {
                ContextCompat.getMainExecutor(context).execute {
                    Toast.makeText(context, R.string.battery_save_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    companion object {
        private val saver = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-battery-save").apply { isDaemon = true } }
        private const val EXTRA_ID = "id"
        private const val EXTRA_ENTRY = "entry"
        private const val EXTRA_NAME = "name"
        private val MINUTES = listOf(1, 2, 5, 10, 15, 20, 30, 45, 60, 90, 120, 240, 480)

        /** The screen for distro [installId], or for its app [entryId]. */
        fun intent(context: Context, installId: String, entryId: String? = null, name: String = ""): Intent =
            Intent(context, BatteryActivity::class.java)
                .putExtra(EXTRA_ID, installId)
                .putExtra(EXTRA_ENTRY, entryId)
                .putExtra(EXTRA_NAME, name)
    }
}
