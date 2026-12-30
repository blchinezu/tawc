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
import kotlinx.coroutines.asCoroutineDispatcher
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
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.ratesMhz
import me.phie.tawc.sync.SyncEngine
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.ChoiceDropdown.Item
import me.phie.tawc.ui.GuiScaleSlider
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.deskFullscreenItems
import me.phie.tawc.ui.verticalLp
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Battery and display choices of a distro, or of one of its apps, where every
 * choice can also be left to the distro, for a website to its browser and for
 * what runs in a terminal to the Terminal tile (notes/battery.md). Each pick
 * is saved at once and applies to running apps.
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
    /** Shows what the main screen's comes to, too. */
    private var deskScale: GuiScaleSlider? = null
    private var distro = ""
    /** The name of what the entry follows: a website's browser, a terminal's Terminal tile. */
    private var browser: String? = null
    /** The entry is the Terminal tile or runs in a terminal. */
    private var isTerminal = false
    /** The entry is a browser, which websites follow. */
    private var isBrowser = false
    /** Counts the picks, so that a [load] can tell that it is out of date. */
    private var picks = 0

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
            var shown: Loaded? = null
            // Again when sync changed something: a pick saves all choices,
            // also those that are out of date here.
            SyncEngine.changes.collect {
                var new: Loaded?
                do {
                    val before = picks
                    // Where picks are saved, so after those that came before.
                    new = withContext(saver.asCoroutineDispatcher()) { load() }
                } while (picks != before)
                if (new == null) return@collect finish()
                // Picks of the user's are on the screen already.
                if (new == shown?.copy(settings = settings, display = display)) return@collect
                shown = new
                show(new)
            }
        }
    }

    private data class Loaded(
        val settings: BatterySettings,
        val display: DisplaySettings,
        val defaults: BatteryRules,
        val displayDefaults: WindowScale,
        val distro: String,
        val browser: String?,
        val isBrowser: Boolean,
        val isTerminal: Boolean = false,
    )

    private fun load(): Loaded? {
        val context = applicationContext
        val inst = store.load(installId) ?: return null
        val distro = DistroRegistry.displayLabel(inst)
        val entry = entryId ?: return Loaded(
            inst.battery ?: BatterySettings(), inst.display ?: DisplaySettings(),
            BatteryRules(), WindowScale.DEFAULT, distro, browser = null, isBrowser = false,
        )
        val entries = LauncherStore(context).load(installId)
        val fields = entries?.fields(entry)
        val followed = WebApps.followed(context, inst, entry, running = false)
        val above = followed?.let { entries?.fields(it) }
        val found = LauncherEntry.list(context, inst)
        val isTerminal = LauncherEntry.Builtin.TERM.id.let { it == entry || it == followed }
        return Loaded(
            fields?.battery ?: BatterySettings(), fields?.display ?: DisplaySettings(),
            BatteryRules.of(above?.battery, BatterySettings.TERMINAL.takeIf { isTerminal }, inst.battery), WindowScale.of(above?.display, inst.display), distro,
            browser = followed?.let { id -> found.firstOrNull { it.id == id }?.name },
            isBrowser = found.any { it.id == entry && it.browser && it.web == null },
            isTerminal = isTerminal,
        )
    }

    private fun show(new: Loaded) {
        settings = new.settings
        display = new.display
        defaults = new.defaults
        displayDefaults = new.displayDefaults
        distro = new.distro
        browser = new.browser
        isBrowser = new.isBrowser
        isTerminal = new.isTerminal
        build()
    }

    private fun build() {
        form.removeAllViews()
        deskScale = null
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        text(
            when {
                entryId == null -> getString(R.string.battery_intro_distro, distro)
                browser != null -> getString(R.string.battery_intro_web, name, browser)
                isBrowser -> getString(R.string.battery_intro_browser, name)
                isTerminal -> getString(R.string.battery_intro_terminal, name)
                else -> getString(R.string.battery_intro_app, name)
            }
        )
        val normal = Item(PowerMode.NORMAL, getString(R.string.battery_normal), getString(R.string.battery_normal_detail))
        val sliced = Item(PowerMode.THROTTLED, getString(R.string.battery_throttled), getString(R.string.battery_throttled_back_detail))
        val pause = Item(PowerMode.PAUSE, getString(R.string.battery_pause), getString(R.string.battery_pause_detail))
        choice(
            R.string.battery_foreground,
            listOf(normal, Item(PowerMode.THROTTLED, getString(R.string.battery_throttled), getString(R.string.battery_throttled_front_detail))),
            settings.foreground, defaults.foreground,
        ) { settings.copy(foreground = it) }
        // The Terminal tile has a default of its own here, not the distro's.
        val inBackground: (String) -> String =
            if (isTerminal && browser == null) { value -> getString(R.string.battery_default_browser, name, value) } else ::followed
        choice(R.string.battery_background, listOf(normal, sliced, pause), settings.background, defaults.background, inBackground) {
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
            inBackground,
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
        text(getString(if (isTerminal) R.string.battery_terminal_detail else R.string.battery_left_alone))

        if (isTerminal) textSize() else sizes()
        dropdown(
            R.string.desk_fullscreen, deskFullscreenItems(),
            display.deskFullscreen, displayDefaults.deskFullscreen ?: Settings.deskFullscreen, ::followedScale, always = true,
        ) { saveDisplay(display.copy(deskFullscreen = it)) }
        text(getString(if (isTerminal) R.string.desk_fullscreen_detail_terminal else R.string.desk_fullscreen_detail))
        minRate()
        dropdown(
            R.string.display_blur_recents, onOff(R.string.display_blur_recents_on_detail, R.string.display_blur_recents_off_detail),
            display.blurRecents, displayDefaults.blurRecents,
        ) { saveDisplay(display.copy(blurRecents = it)) }
        text(getString(if (entryId == null) R.string.display_blur_recents_detail_distro else R.string.display_blur_recents_detail))
    }

    /** All that a terminal's size is about. */
    private fun textSize() {
        val steps = ((Settings.MAX_TERMINAL_SCALE - Settings.MIN_TERMINAL_SCALE) / Settings.TERMINAL_SCALE_STEP).roundToInt()
        val scales = (0..steps).map { Settings.snapTerminalScale(Settings.MIN_TERMINAL_SCALE + it * Settings.TERMINAL_SCALE_STEP) }
        fun step(scale: Float) = scales.minBy { abs(it - scale) }
        val default = step(displayDefaults.text ?: Settings.terminalScale)
        val name = Settings.formatTerminalScale(default)
        slider(
            R.string.display_text_scale, scales, display.textScale?.let(::step), default, Settings::formatTerminalScale,
            if (browser == null) getString(R.string.display_app_wide, name) else followed(name),
        ) { display.copy(textScale = it) }
    }

    private fun sizes() {
        val fullSize = (displayDefaults.resolution * 100).roundToInt()
        fun percent(value: Int) = getString(R.string.display_percent, value)
        slider(
            R.string.display_resolution, DisplaySettings.RESOLUTIONS, display.resolution, fullSize, ::percent,
            // For a distro there is nothing to follow.
            if (entryId == null) null else followed(percent(fullSize)),
        ) { display.copy(resolution = it?.takeUnless { entryId == null && it == fullSize }) }
        text(getString(R.string.display_resolution_detail))
        guiScale(R.string.gui_scale_main, display.guiScale, { displayDefaults.gui ?: Settings.guiScale }, { Screens.main() }) {
            display.copy(guiScale = it)
        }
        deskScale = deskScale()
        guiScale(
            R.string.gui_scale_external, display.externalGuiScale,
            { displayDefaults.externalGui ?: Settings.externalGuiScale }, { Screens.external() },
        ) { display.copy(externalGuiScale = it) }
        text(getString(R.string.display_gui_scale_detail))
    }

    /** The item that leaves a choice to the distro or to [browser], where it is [value]. */
    private fun followed(value: String): String =
        browser?.let { getString(R.string.battery_default_browser, it, value) } ?: getString(R.string.battery_default, value)

    /** The same for what Settings has a choice of, too. */
    private fun followedScale(value: String): String =
        if (entryId == null) getString(R.string.display_app_wide, value) else followed(value)

    /** [above]: what applies without a choice here. */
    private fun guiScale(title: Int, chosen: Float?, above: () -> Float?, screen: () -> Screen?, change: (Float?) -> DisplaySettings) {
        val automatic = { screen()?.automatic }
        val inherited = GuiScaleSlider.Inherited(::followedScale) { GuiScale.resolve(automatic(), above()) }
        add(GuiScaleSlider(this, title, chosen, inherited, listOf(GuiScaleSlider.Rule.automatic(automatic))) { saveDisplay(change(it)) })
    }

    /** The one with keyboard and mouse. */
    private fun deskScale(): GuiScaleSlider {
        val usual = {
            val automatic = Screens.main().automatic
            GuiScale.resolve(automatic, display.guiScale, displayDefaults.gui, Settings.guiScale) ?: automatic
        }
        val above = { displayDefaults.deskGui ?: Settings.deskGuiScale }
        val inherited = GuiScaleSlider.Inherited(
            { value -> followedScale(if (above() == GuiScale.OFF) getString(R.string.gui_scale_off) else value) },
            { GuiScale.withKeyboardAndMouse(usual(), above()) },
        )
        return GuiScaleSlider(this, R.string.gui_scale_desk, display.deskGuiScale, inherited, GuiScaleSlider.Rule.desk(usual)) {
            saveDisplay(display.copy(deskGuiScale = it))
        }.also(::add)
    }

    private fun add(slider: GuiScaleSlider) {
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
            if (entryId == null) null else followed(name(default)),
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

    /** One setting. An app gets "Distro default" on top, a website "Zen
     *  default", an SSH connection "Terminal default"; a distro shows the built-in default as chosen. */
    private fun <T : Any> choice(
        title: Int,
        items: List<Item<T>>,
        chosen: T?,
        default: T,
        follow: (String) -> String = ::followed,
        change: (T?) -> BatterySettings,
    ) = dropdown(title, items, chosen, default, follow) { save(change(it)) }

    private fun <T : Any> dropdown(
        title: Int,
        items: List<Item<T>>,
        chosen: T?,
        default: T,
        /** The name of the item without a choice, from that of [default]. */
        follow: (String) -> String = ::followed,
        /** A distro has that item too: there is a choice above its own. */
        always: Boolean = false,
        pick: (T?) -> Unit,
    ) {
        val follows = always || entryId != null
        val pad = (16 * resources.displayMetrics.density).toInt()
        form.addView(
            TextView(this).apply {
                text = getString(title)
                textSize = 14f
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        val all = ArrayList<Item<T?>>()
        if (follows) {
            val name = items.firstOrNull { it.value == default }?.name.orEmpty()
            all += Item(null, follow(name))
        }
        for (i in items) all += Item(i.value, i.name, i.detail)
        val dropdown = ChoiceDropdown<T?>(this, all, chosen ?: default.takeUnless { follows }) {
            // A distro's default is no choice: it follows a new one.
            pick(it.takeUnless { !follows && it == default })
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
        deskScale?.show()
        val stored = new.takeUnless { it.isEmpty }
        store("display", stored, { it.copy(display = stored) }) { WindowScale.changes.update { it + 1 } }
    }

    /** Write a distro's choices with [change], or an app's as [field]. */
    private fun store(field: String, value: Any?, change: (Installation) -> Installation, saved: () -> Unit) {
        val context = applicationContext
        val (id, entry) = installId to entryId
        picks++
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
            // An app's are in LauncherStore, which it follows.
            if (entry == null) SyncEngine.kick()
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
