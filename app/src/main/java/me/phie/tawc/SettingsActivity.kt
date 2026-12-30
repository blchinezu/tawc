package me.phie.tawc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.text.inSpans
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.update
import me.phie.tawc.audio.AudioBridge
import me.phie.tawc.audio.AudioDevices
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.camera.CameraServer
import me.phie.tawc.compositor.MouseWatcher
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockPassword
import me.phie.tawc.lock.LockPasswordDialog
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.ManageBindsActivity
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.buildAndoCommitRow
import me.phie.tawc.install.buildMirrorRegionRow
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.licenses.LicensesActivity
import me.phie.tawc.session.Capture
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.GuiScaleSlider
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.choiceGroup
import me.phie.tawc.ui.deskFullscreenItems
import me.phie.tawc.ui.graphicsBackendGroup
import me.phie.tawc.ui.pointerEmulationGroup
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp

/**
 * App settings screen. Reachable from the home screen's ⋮ menu and a
 * drawer row's ⋮. The first card holds per-install settings for
 * [EXTRA_ID] (else the open distro, [OpenDistro]); the rest are global. Each section is its own card with a bold title at the top
 * followed by the section's controls. Add a new section by building a
 * card via [buildSectionCard] and adding it to `scaffold.content`.
 *
 * Picks are saved immediately on selection — no Save button to
 * accidentally forget. Graphics-driver picks land in [Settings] and
 * are read by [me.phie.tawc.install.RootfsEnv] on the **next** rootfs
 * spawn, so already-running clients keep their existing env until
 * restart. Render-time toggles (e.g. [Settings.tintBuffersByType])
 * are also pushed straight into the compositor via [NativeBridge] so
 * the live frame reflects the change immediately.
 */
class SettingsActivity : TawcActivity() {

    private val store by lazy { InstallationStore(this) }

    /** Serializes ando and mirror commits so rapid taps land in click order. */
    private val andoCommitExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Holds the open-distro card; refilled in [onResume] so a distro
     *  switch or uninstall while we were in the back stack re-renders. */
    private lateinit var distroSlot: FrameLayout

    private lateinit var micCheckbox: CheckBox
    private lateinit var cameraCheckbox: CheckBox

    /** Sent to Android's settings for this toggle's permission; ticked on return if it's there. */
    private var awaited: Pair<CheckBox, String>? = null

    /** Ticking the microphone asks for RECORD_AUDIO; a denial unticks it. */
    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            Settings.micEnabled = true
        } else {
            denied(micCheckbox, Manifest.permission.RECORD_AUDIO, R.string.settings_audio_mic_denied)
        }
    }

    /** Ticking the camera asks for CAMERA; a denial unticks it. */
    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            Settings.cameraEnabled = true
            CameraServer.refresh(this)
        } else {
            denied(cameraCheckbox, Manifest.permission.CAMERA, R.string.settings_camera_denied)
        }
    }

    private fun denied(box: CheckBox, permission: String, text: Int) {
        box.isChecked = false
        if (shouldShowRequestPermissionRationale(permission)) {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            return
        }
        // After two refusals Android answers for the user, without asking.
        MaterialAlertDialogBuilder(this)
            .setTitle(text)
            .setMessage(R.string.settings_permission_blocked)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.settings_permission_open) { _, _ ->
                awaited = box to permission
                startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null),
                    ),
                )
            }
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scaffold = buildChildScreen(getString(R.string.title_settings))
        val pad = (16 * resources.displayMetrics.density).toInt()
        // Scroll so the last card isn't squeezed on short screens.
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        distroSlot = FrameLayout(this)
        column.addView(distroSlot, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad))
        column.addView(
            buildSectionCard(getString(R.string.settings_appearance), buildAppearanceSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(buildScaleCard(), verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad))
        column.addView(
            buildSectionCard(getString(R.string.settings_keyboard_button), buildKeyboardButtonSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        // The magenta SHM tint ships in release on purpose: it's a
        // supported diagnostic for GPU-fallback issues on user devices,
        // not a debug-build-only tool. Only the default differs per
        // build type (BuildConfig.TINT_BUFFERS_BY_TYPE_DEFAULT: on in
        // debug, off in release).
        column.addView(
            buildSectionCard(getString(R.string.settings_graphics_driver), buildGraphicsSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(
                getString(R.string.settings_pointer_emulation),
                pointerEmulationGroup(Settings.pointerEmulation) {
                    Settings.pointerEmulation = it
                    NativeBridge.nativeSetPointerEmulation(it.ordinal)
                },
            ),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_pen), buildPenSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_audio), buildAudioSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_camera), buildCameraSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_notifications), buildNotificationSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.lock_password_title), buildLockPassword()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.zt_title), buildZeroTierSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_compatibility), buildCompatibilitySettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )
        column.addView(
            buildSectionCard(getString(R.string.settings_about), buildAboutSettings()),
            verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
        )

        scaffold.content.addView(
            ScrollView(this).apply { addView(column, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) },
            LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
        )
        setContentView(scaffold.root)
    }

    override fun onResume() {
        super.onResume()
        awaited?.let { (box, permission) ->
            awaited = null
            if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) box.isChecked = true
        }
        distroSlot.removeAllViews()
        // A drawer row's ⋮ names its install; otherwise the open one.
        val inst = intent.getStringExtra(EXTRA_ID)
            ?.takeIf { Installation.isValidId(it) }
            ?.let { store.load(it) }
            ?: OpenDistro.resolve(store)
        if (inst == null) {
            distroSlot.visibility = android.view.View.GONE
        } else {
            distroSlot.visibility = android.view.View.VISIBLE
            distroSlot.addView(buildDistroCard(inst))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Queued commits still run; this only lets the worker exit.
        andoCommitExecutor.shutdown()
    }

    private fun buildLockPassword(): android.view.View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val password = LockPassword(this)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                setText(R.string.lock_password_detail)
                textSize = 13f
                alpha = 0.7f
            })
            addView(
                tonalButton(getString(R.string.lock_password_set)) {
                    var old: String? = null
                    fun choose() = LockPasswordDialog.choose(this@SettingsActivity, old = old) {}
                    // Nobody else's to set or change, also from another device. Without any lock there is nothing to ask for yet.
                    if (!password.isSet && !DistroLock.hasScreenLock(this@SettingsActivity)) choose()
                    else DistroLock.authenticate(this@SettingsActivity, getString(R.string.lock_password_title), typed = { old = it }) { ok -> if (ok) choose() }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
            )
        }
    }

    /**
     * Settings stored on the open install: ando (all methods), the
     * package mirror (distros with presets) and storage binds
     * (tawcroot, when this build declares all-files access). All gated
     * to READY/FAILED so an edit can't race the service's own metadata
     * writes; FAILED stays editable since a bad bind is one way a slot
     * fails.
     */
    private fun buildDistroCard(inst: Installation): android.view.View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = DistroRegistry.displayLabel(inst)
        // Distro line only when the label doesn't already say it, as
        // on the home screen.
        val displayName = DistroRegistry.forInstallation(inst)?.displayName
            ?: inst.osName
            ?: "${inst.distro.replaceFirstChar { it.titlecase() }} (${inst.arch})"
        if (title != displayName) {
            body.addView(TextView(this).apply {
                text = displayName
                textSize = 14f
                alpha = 0.7f
            })
        }
        val editable = inst.state == Installation.State.READY || inst.state == Installation.State.FAILED
        if (!editable) {
            body.addView(TextView(this).apply {
                text = getString(R.string.settings_distro_unavailable)
                textSize = 14f
                setPadding(0, pad / 2, 0, 0)
            })
        } else {
            body.addView(
                buildAndoCommitRow(this, store, inst, andoCommitExecutor),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
            )
            body.addView(
                me.phie.tawc.lock.buildLockCommitRow(this, store, inst, andoCommitExecutor),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
            )
            body.addView(
                tonalButton(getString(R.string.battery_title)) {
                    startActivity(me.phie.tawc.battery.BatteryActivity.intent(this, inst.id))
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
            )
            if (inst.state == Installation.State.READY && inst.method == TawcrootMethod.KEY) {
                body.addView(
                    tonalButton(getString(R.string.sync_title)) {
                        startActivity(me.phie.tawc.sync.SyncActivity.intent(this, inst.id))
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
                )
            }
            buildMirrorRegionRow(this, store, inst, andoCommitExecutor)?.let {
                body.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = pad / 2 })
            }
            if (inst.method == TawcrootMethod.KEY && AllFilesAccess.declared(this)) {
                body.addView(
                    tonalButton(getString(R.string.distro_info_manage_binds)) {
                        startActivity(ManageBindsActivity.intentForInstall(this, inst.id))
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = pad / 2 },
                )
            }
        }
        return buildSectionCard(title, body)
    }

    /**
     * Light / dark for TAWC's screens and its Linux apps, by default
     * following Android (notes/appearance.md).
     */
    private fun buildAppearanceSettings(): android.view.View {
        val rowPad = (6 * resources.displayMetrics.density).toInt()
        val group = choiceGroup()
        for (mode in Settings.Appearance.entries) {
            val (name, detail) = when (mode) {
                Settings.Appearance.FOLLOW -> R.string.appearance_follow to R.string.appearance_follow_detail
                Settings.Appearance.LIGHT -> R.string.appearance_light to R.string.appearance_light_detail
                Settings.Appearance.DARK -> R.string.appearance_dark to R.string.appearance_dark_detail
            }
            group.addView(
                android.widget.RadioButton(this).apply {
                    id = mode.ordinal + 1
                    text = androidx.core.text.buildSpannedString {
                        append(getString(name))
                        append('\n')
                        inSpans(android.text.style.RelativeSizeSpan(0.85f)) { append(getString(detail)) }
                    }
                    textSize = 15f
                    isChecked = mode == Settings.appearance
                    setPadding(0, rowPad, 0, rowPad)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }
        group.setOnCheckedChangeListener { _, checkedId ->
            val mode = Settings.Appearance.entries.firstOrNull { it.ordinal + 1 == checkedId } ?: return@setOnCheckedChangeListener
            if (mode == Settings.appearance) return@setOnCheckedChangeListener
            Settings.appearance = mode
            me.phie.tawc.notify.LinuxAppearance.changed(this)
            // Recreates the AppCompat screens, this one included.
            me.phie.tawc.ui.ThemeMode.apply()
        }
        return group
    }

    private fun buildSectionCard(title: String, body: android.view.View): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val card = tawcCard()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(cardPad, cardPad, cardPad, cardPad)
        }
        column.addView(
            TextView(this).apply {
                text = title
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        column.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        card.addView(column)
        return card
    }

    private fun buildGraphicsSettings(): android.view.View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                graphicsBackendGroup(Settings.graphicsBackend) { Settings.graphicsBackend = it },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
            addView(buildTintBuffersCheckbox(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun buildTintBuffersCheckbox(): CheckBox {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        return CheckBox(this).apply {
            text = getString(R.string.settings_tint_buffers_by_type)
            textSize = 15f
            isChecked = Settings.tintBuffersByType
            setPadding(0, cardPad / 2, 0, cardPad / 2)
            setOnCheckedChangeListener { _, checked ->
                Settings.tintBuffersByType = checked
                NativeBridge.nativeSetTintBuffersByType(checked)
            }
        }
    }

    /**
     * Linux audio (notes/audio.md): the stack on/off, where sound goes,
     * and the microphone. Device picks apply to running streams at once;
     * the on/off switch applies from the next app or terminal started.
     */
    private fun buildAudioSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val enabled = CheckBox(this).apply {
            text = getString(R.string.settings_audio_enabled)
            textSize = 15f
            isChecked = Settings.audioEnabled
            setPadding(0, cardPad / 2, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                Settings.audioEnabled = checked
                if (!checked) AudioStack.stopAll()
            }
        }
        column.addView(enabled, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        column.addView(
            TextView(this).apply {
                text = getString(R.string.settings_audio_detail)
                textSize = 13f
                alpha = 0.7f
                setPadding(0, 0, 0, cardPad / 2)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        column.addView(
            devicePicker(R.string.settings_audio_output, { AudioDevices.outputs(this) },
                { Settings.audioOutputDevice }, { Settings.audioOutputDevice = it }),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = cardPad / 2 },
        )
        micCheckbox = CheckBox(this).apply {
            text = getString(R.string.settings_audio_mic)
            textSize = 15f
            isChecked = Settings.micEnabled
            setPadding(0, cardPad / 2, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                when {
                    !checked -> Settings.micEnabled = false
                    AudioBridge.micPermitted(this@SettingsActivity) -> Settings.micEnabled = true
                    else -> requestMic.launch(Manifest.permission.RECORD_AUDIO)
                }
                Capture.refresh()
            }
        }
        column.addView(micCheckbox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        column.addView(
            TextView(this).apply {
                text = getString(R.string.settings_audio_mic_detail)
                textSize = 13f
                alpha = 0.7f
                setPadding(0, 0, 0, cardPad / 2)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        column.addView(
            devicePicker(R.string.settings_audio_input, { AudioDevices.inputs(this) },
                { Settings.audioInputDevice }, { Settings.audioInputDevice = it }),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        return column
    }

    /** ZeroTier networks for distros (notes/zerotier.md): a summary and the way in. */
    private fun buildZeroTierSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nets = me.phie.tawc.zerotier.ZeroTier.state.value.networks
        column.addView(TextView(this).apply {
            text = if (nets.isEmpty()) {
                getString(R.string.zt_settings_none)
            } else {
                resources.getQuantityString(R.plurals.zt_settings_count, nets.size, nets.size, nets.joinToString { it.label })
            }
            textSize = 14f
            setPadding(0, cardPad / 2, 0, cardPad / 2)
        })
        column.addView(tonalButton(getString(R.string.zt_settings_open)) {
            startActivity(me.phie.tawc.zerotier.ZeroTierActivity.intent(this))
        })
        return column
    }

    /**
     * Linux app notifications in Android (notes/notifications.md): on/off,
     * keeping them after the distro stops, and Android's per-app channels.
     */
    private fun buildNotificationSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun check(textRes: Int, detailRes: Int, value: Boolean, onChange: (Boolean) -> Unit) {
            column.addView(
                CheckBox(this).apply {
                    text = getString(textRes)
                    textSize = 15f
                    isChecked = value
                    setPadding(0, cardPad / 2, 0, 0)
                    setOnCheckedChangeListener { _, checked -> onChange(checked) }
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
            column.addView(
                TextView(this).apply {
                    text = getString(detailRes)
                    textSize = 13f
                    alpha = 0.7f
                    setPadding(0, 0, 0, cardPad / 2)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }
        check(R.string.settings_notifications_enabled, R.string.settings_notifications_detail, Settings.linuxNotifications) {
            Settings.linuxNotifications = it
            me.phie.tawc.notify.SessionBus.notificationsChanged(it)
            if (!it) me.phie.tawc.notify.LinuxNotifications.cancelAll()
        }
        check(R.string.settings_notifications_keep, R.string.settings_notifications_keep_detail, Settings.keepLinuxNotifications) {
            Settings.keepLinuxNotifications = it
            if (!it) me.phie.tawc.notify.LinuxNotifications.dropOrphans()
        }
        column.addView(tonalButton(getString(R.string.settings_notifications_per_app)) {
            startActivity(
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName),
            )
        })
        return column
    }

    /** The pen as a mouse or as a finger (notes/input.md "Pen"). */
    private fun buildPenSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            CheckBox(this).apply {
                text = getString(R.string.settings_pen_as_mouse)
                textSize = 15f
                isChecked = Settings.penAsMouse
                setPadding(0, cardPad / 2, 0, 0)
                setOnCheckedChangeListener { _, checked ->
                    Settings.penAsMouse = checked
                    MouseWatcher.refresh()
                }
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        column.addView(
            TextView(this).apply {
                text = getString(R.string.settings_pen_as_mouse_detail)
                textSize = 13f
                alpha = 0.7f
                setPadding(0, 0, 0, cardPad / 2)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        return column
    }

    /** Cameras for Linux apps as /dev/video* (notes/camera.md). */
    private fun buildCameraSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cameraCheckbox = CheckBox(this).apply {
            text = getString(R.string.settings_camera_enabled)
            textSize = 15f
            isChecked = Settings.cameraEnabled
            setPadding(0, cardPad / 2, 0, 0)
            setOnCheckedChangeListener { _, checked ->
                when {
                    !checked -> {
                        Settings.cameraEnabled = false
                        CameraServer.refresh(this@SettingsActivity)
                    }
                    CameraServer.permitted(this@SettingsActivity) -> {
                        Settings.cameraEnabled = true
                        CameraServer.refresh(this@SettingsActivity)
                    }
                    else -> requestCamera.launch(Manifest.permission.CAMERA)
                }
                Capture.refresh()
            }
        }
        column.addView(cameraCheckbox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        column.addView(
            TextView(this).apply {
                text = getString(R.string.settings_camera_detail)
                textSize = 13f
                alpha = 0.7f
                setPadding(0, 0, 0, cardPad / 2)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        return column
    }

    /**
     * Button showing the current pick; opens a list of the connected
     * devices plus "Android default". A saved device that isn't
     * connected stays listed, so it can stay picked for next time.
     */
    private fun devicePicker(
        titleRes: Int,
        devices: () -> List<AudioDevices.Device>,
        get: () -> String,
        set: (String) -> Unit,
    ): MaterialButton {
        lateinit var button: MaterialButton
        fun label(list: List<AudioDevices.Device>): String {
            val key = get()
            val name = when {
                key.isEmpty() -> getString(R.string.settings_audio_device_default)
                else -> list.firstOrNull { it.key == key }?.label
                    ?: getString(R.string.settings_audio_device_absent)
            }
            return getString(titleRes, name)
        }
        button = tonalButton(label(devices())) {
            val list = devices()
            val key = get()
            val keys = ArrayList<String>()
            val names = ArrayList<String>()
            keys += ""
            names += getString(R.string.settings_audio_device_default)
            for (d in list) {
                keys += d.key
                names += d.label
            }
            if (key.isNotEmpty() && key !in keys) {
                keys += key
                names += getString(R.string.settings_audio_device_absent)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(titleRes, "").trimEnd(' ', ':'))
                .setSingleChoiceItems(names.toTypedArray(), keys.indexOf(key).coerceAtLeast(0)) { dialog, which ->
                    set(keys[which])
                    AudioBridge.applyRouting()
                    button.text = label(list)
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        return button
    }

    private fun buildCompatibilitySettings(): android.view.View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(buildXwaylandCheckbox(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun buildXwaylandCheckbox(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val checkbox = CheckBox(this).apply {
            text = getString(R.string.settings_xwayland)
            textSize = 15f
            isChecked = Settings.xwayland
            setPadding(0, cardPad / 2, 0, cardPad / 2)
            setOnCheckedChangeListener { _, checked ->
                Settings.xwayland = checked
                NativeBridge.nativeSetXwaylandEnabled(checked)
            }
        }
        column.addView(checkbox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return column
    }

    /**
     * Application ID and version, plus the way into the licenses index.
     * The identity line is selectable because the README asks bug
     * reporters to quote their app version — make that copyable rather
     * than something to squint at and retype.
     */
    private fun buildAboutSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            TextView(this).apply {
                text = getString(
                    R.string.settings_about_detail,
                    BuildConfig.APPLICATION_ID,
                    BuildConfig.VERSION_NAME,
                )
                textSize = 14f
                setTextIsSelectable(true)
                setPadding(0, cardPad / 2, 0, cardPad)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        column.addView(
            tonalButton(getString(R.string.settings_about_licenses)) {
                startActivity(Intent(this, LicensesActivity::class.java))
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        return column
    }

    /** The floating keyboard button's opacity; open windows follow it at once. */
    private fun buildKeyboardButtonSettings(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val min = Settings.MIN_KEYBOARD_BUTTON_OPACITY
        val title = TextView(this).apply {
            textSize = 15f
            text = getString(R.string.settings_keyboard_button_opacity, Settings.keyboardButtonOpacity)
        }
        val slider = SeekBar(this).apply {
            max = 100 - min
            progress = Settings.keyboardButtonOpacity - min
            setPadding(cardPad, cardPad / 2, cardPad, cardPad / 2)
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                title.text = getString(R.string.settings_keyboard_button_opacity, min + progress)
                if (fromUser) Settings.keyboardButtonOpacity = min + progress
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@SettingsActivity).apply {
                textSize = 14f
                text = getString(R.string.settings_keyboard_button_detail)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(slider, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun buildScaleCard(): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val card = tawcCard()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(cardPad, cardPad, cardPad, cardPad)
            clipToPadding = false
            addView(buildTerminalScaleSlider(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val usual = { Settings.guiScale ?: Screens.main().automatic }
            val desk = guiScaleSlider(R.string.gui_scale_desk, Settings.deskGuiScale, GuiScaleSlider.Rule.desk(usual)) {
                Settings.deskGuiScale = it
                guiScaleChanged()
            }
            addView(guiScaleSlider(R.string.gui_scale_main, Settings.guiScale, listOf(GuiScaleSlider.Rule.automatic { Screens.main().automatic })) {
                Settings.guiScale = it
                guiScaleChanged()
                desk.show()
            }.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(desk.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(guiScaleSlider(R.string.gui_scale_external, Settings.externalGuiScale, listOf(GuiScaleSlider.Rule.automatic { Screens.external()?.automatic })) {
                Settings.externalGuiScale = it
                guiScaleChanged()
            }.view, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = cardPad / 2))
            addView(TextView(this@SettingsActivity).apply {
                textSize = 14f
                text = getString(R.string.settings_gui_scale_detail)
            }, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = cardPad))
            addView(TextView(this@SettingsActivity).apply {
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                text = getString(R.string.desk_fullscreen)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ChoiceDropdown(this@SettingsActivity, deskFullscreenItems(), Settings.deskFullscreen) {
                Settings.deskFullscreen = it
                WindowScale.changes.update { changes -> changes + 1 }
            }.view, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = cardPad / 2))
            addView(TextView(this@SettingsActivity).apply {
                textSize = 14f
                text = getString(R.string.settings_desk_fullscreen_detail)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        card.addView(column)
        return card
    }

    /** The compositor has the main screen's; the windows with a choice of
     *  their own work out what it comes to with the app-wide ones. */
    private fun guiScaleChanged() {
        NativeBridge.nativeSetOutputScale(Settings.outputScale)
        WindowScale.changes.update { it + 1 }
    }

    /** The first of [rules] is the default: for that [onPick] gets null, as [Settings] has it. */
    private fun guiScaleSlider(title: Int, chosen: Float?, rules: List<GuiScaleSlider.Rule>, onPick: (Float?) -> Unit): GuiScaleSlider =
        GuiScaleSlider(this, title, chosen ?: rules.first().choice, null, rules) { choice ->
            onPick(choice.takeUnless { it == rules.first().choice })
        }.apply {
            label.textSize = 16f
            label.setTypeface(label.typeface, Typeface.BOLD)
        }

    /** Applied by the terminal pane on resume. */
    private fun buildTerminalScaleSlider(): android.view.View = buildScaleSlider(
        R.string.settings_terminal_scale,
        Settings.MIN_TERMINAL_SCALE, Settings.MAX_TERMINAL_SCALE, Settings.TERMINAL_SCALE_STEP,
        Settings.terminalScale, Settings::snapTerminalScale, Settings::formatTerminalScale,
    ) { Settings.terminalScale = it }

    private fun buildScaleSlider(
        titleRes: Int,
        min: Float,
        maxScale: Float,
        step: Float,
        current: Float,
        snap: (Float) -> Float,
        format: (Float) -> String,
        onChange: (Float) -> Unit,
    ): android.view.View {
        val cardPad = (12 * resources.displayMetrics.density).toInt()
        val steps = ((maxScale - min) / step + 0.5f).toInt()
        val title = TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            text = getString(titleRes, format(current))
        }
        val slider = SeekBar(this).apply {
            max = steps
            progress = ((current - min) / step + 0.5f).toInt()
            setPadding(cardPad, cardPad / 2, cardPad, cardPad / 2)
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                val scale = snap(min + progress * step)
                title.text = getString(titleRes, format(scale))
                if (fromUser) onChange(scale)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(slider, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    companion object {
        /** Install whose card leads the screen; default the open one. */
        const val EXTRA_ID = "id"
    }
}
