package me.phie.tawc.pages

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.BuildConfig
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.TawcActivity
import me.phie.tawc.apk.InstallApkActivity
import me.phie.tawc.audio.AudioBridge
import me.phie.tawc.audio.AudioDevices
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.camera.CameraServer
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.AppLists
import me.phie.tawc.launcher.DefaultBrowser
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.TileActions
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.levels.Level
import me.phie.tawc.licenses.LicensesActivity
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.lock.LockPassword
import me.phie.tawc.lock.LockPasswordDialog
import me.phie.tawc.notify.LinuxAppearance
import me.phie.tawc.notify.LinuxNotifications
import me.phie.tawc.notify.SessionBus
import me.phie.tawc.session.Capture
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowBox
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.ThemeMode
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.group
import me.phie.tawc.ui.heading
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pick
import me.phie.tawc.ui.radioRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.update.Updates
import me.phie.tawc.zerotier.ZeroTier

/** What counts for all of TAWC, or for this device (notes/home.md). A distro's own is on its page. */
class SettingsPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var scroll: PageColumn
    private lateinit var run: RunPageRows
    private val places = HashMap<Route, Row>()

    private val theme by lazy { RowGroup(context) }
    private lateinit var sound: Row
    private lateinit var camera: Row
    private lateinit var notifications: Row
    private lateinit var networks: Row
    private lateinit var links: Row
    private lateinit var lock: Row

    private val cameraAsk = Permission(this, "camera", Manifest.permission.CAMERA, R.string.settings_camera_denied) { ok ->
        if (ok) {
            Settings.cameraEnabled = true
            CameraServer.refresh(context)
            Capture.refresh()
        }
        camera.checked = Settings.cameraEnabled
    }

    override fun create(): View {
        scroll = if (host.wide) PageColumn(context, 12, 12) else column()
        scroll.add(context.heading(str(R.string.place_settings)))
        scroll.add(context.subtitle(str(R.string.set_sub)))

        scroll.add(context.label(str(R.string.set_theme)))
        scroll.add(theme)
        showThemes()

        scroll.add(context.label(str(R.string.set_how)))
        run = RunPageRows(this, context, Level.Everywhere, ::open)
        scroll.add(run.group)

        scroll.add(context.label(str(R.string.set_device)))
        sound = to(R.string.set_sound, R.drawable.sym_volume_up, Route.Kind.SOUND)
        camera = context.switchRow(str(R.string.set_camera), str(R.string.set_camera_detail), R.drawable.sym_photo_camera, Settings.cameraEnabled) { on ->
            when {
                !on -> {
                    Settings.cameraEnabled = false
                    CameraServer.refresh(context)
                    Capture.refresh()
                }
                CameraServer.permitted(context) -> {
                    Settings.cameraEnabled = true
                    CameraServer.refresh(context)
                    Capture.refresh()
                }
                else -> cameraAsk.ask()
            }
        }
        notifications = to(R.string.set_notifications, R.drawable.sym_notifications, Route.Kind.NOTIFICATIONS)
        networks = to(R.string.set_networks, R.drawable.sym_vpn_lock, Route.Kind.NETWORKS)
        links = to(R.string.set_links, R.drawable.sym_open_in_new, Route.Kind.LINKS)
        lock = to(R.string.set_lock_password, R.drawable.sym_password, Route.Kind.LOCK_PASSWORD)
        scroll.add(
            context.group(
                sound, camera, notifications, networks, links,
                context.switchRow(str(R.string.set_mobile_data), str(R.string.set_mobile_detail), R.drawable.sym_download, Settings.syncOverMobile) { on ->
                    Settings.syncOverMobile = on
                    // Something may be waiting for just this answer.
                    if (on) me.phie.tawc.sync.SyncEngine.kick(0)
                },
                lock,
            ),
        )

        scroll.add(context.label(str(R.string.set_more)))
        scroll.add(
            context.group(
                context.row(str(R.string.set_install_apk), str(R.string.set_install_apk_detail), R.drawable.sym_inventory_2) {
                    activity.startActivity(InstallApkActivity.pick(activity))
                },
                context.row(str(R.string.set_debloater), str(R.string.set_debloater_detail), R.drawable.sym_android) { debloater(activity, ::open) },
                to(R.string.set_troubleshooting, R.drawable.sym_build, Route.Kind.TROUBLESHOOTING, R.string.set_troubleshooting_detail),
                to(R.string.set_about, R.drawable.sym_info, Route.Kind.ABOUT).also { it.detail = str(R.string.set_about_detail, BuildConfig.VERSION_NAME) },
            ),
        )
        follow(ZeroTier.state) { state() }
        return scroll
    }

    private fun to(title: Int, icon: Int, kind: Route.Kind, detail: Int = 0): Row {
        val route = Route(kind)
        return context.row(str(title), if (detail == 0) null else str(detail), icon, go = true) { open(route) }.also { places[route] = it }
    }

    override fun onShow() {
        cameraAsk.back()
        state()
        onBeside()
    }

    override fun onBeside() {
        val beside = if (host.wide) host.shownBeside(Place.SETTINGS) else null
        run.choose(beside)
        places.forEach { (route, row) -> row.chosen = route == beside }
    }

    private fun state() {
        sound.detail = str(if (!Settings.audioEnabled) R.string.set_off else if (Settings.micEnabled) R.string.set_sound_both else R.string.set_sound_only)
        camera.checked = Settings.cameraEnabled
        notifications.detail = str(if (!Settings.linuxNotifications) R.string.set_off else if (Settings.keepLinuxNotifications) R.string.set_notifications_kept else R.string.set_notifications_gone)
        val nets = ZeroTier.state.value
        val on = nets.networks.count { it.id in nets.inTunnel }
        networks.detail = when {
            nets.networks.isEmpty() -> str(R.string.set_networks_none)
            on == 0 -> context.resources.getQuantityString(R.plurals.set_networks_count, nets.networks.size, nets.networks.size)
            else -> str(R.string.set_networks_connected, context.resources.getQuantityString(R.plurals.set_networks_count, nets.networks.size, nets.networks.size), on)
        }
        lock.detail = str(
            if (DistroLock.hasScreenLock(context)) R.string.set_lock_not_needed
            else if (LockPassword(context).isSet) R.string.set_lock_set else R.string.set_lock_not_set,
        )
        val ref = DefaultBrowser.current
        links.detail = if (ref == null) str(R.string.set_links_none) else str(R.string.set_links_in, ref.desktopId)
        if (ref != null) scope.launch { links.detail = str(R.string.set_links_in, browserName(context, ref)) }
    }

    // ---- theme --------------------------------------------------------------

    private fun showThemes() {
        val follows = Settings.appearance == Settings.Appearance.FOLLOW
        val shown = if (!context.look.dark) Settings.Appearance.LIGHT else if (context.look.black) Settings.Appearance.BLACK else Settings.Appearance.DARK
        val cards = RowBox(context).apply {
            setPadding(dp(10), dp(12), dp(10), dp(10))
            for ((mode, name, style) in listOf(
                Triple(Settings.Appearance.LIGHT, R.string.set_theme_light, false to false),
                Triple(Settings.Appearance.DARK, R.string.set_theme_dark, true to false),
                Triple(Settings.Appearance.BLACK, R.string.set_theme_black, true to true),
            )) {
                addView(themeCard(context, str(name), style.first, style.second, mode == shown) { choose(mode) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
        }
        val follow = context.switchRow(str(R.string.set_theme_follow), icon = R.drawable.sym_smartphone, on = follows) { on ->
            choose(if (on) Settings.Appearance.FOLLOW else shown)
        }
        follow.detail = str(
            if (!follows) R.string.set_theme_follow_off else if (Settings.darkIsBlack) R.string.set_theme_follow_black else R.string.set_theme_follow_dark,
        )
        val darkIs = context.row(
            str(R.string.set_theme_dark_is), icon = R.drawable.sym_contrast,
            value = str(if (Settings.darkIsBlack) R.string.set_theme_black else R.string.set_theme_dark),
        ) {
            context.pick(
                str(R.string.set_theme_dark_is), null,
                listOf(str(R.string.set_theme_dark) to str(R.string.set_theme_dark_detail), str(R.string.set_theme_black) to str(R.string.set_theme_black_detail)),
                if (Settings.darkIsBlack) 1 else 0,
            ) {
                Settings.darkIsBlack = it == 1
                applied()
            }
        }
        theme.set(listOfNotNull(cards, follow, darkIs.takeIf { follows }))
    }

    private fun choose(mode: Settings.Appearance) {
        if (mode == Settings.appearance) return
        // Whoever looked at black and now follows Android wants black at night.
        if (mode == Settings.Appearance.FOLLOW) {
            if (Settings.appearance == Settings.Appearance.BLACK) Settings.darkIsBlack = true
            if (Settings.appearance == Settings.Appearance.DARK) Settings.darkIsBlack = false
        }
        Settings.appearance = mode
        applied()
    }

    private fun applied() {
        LinuxAppearance.changed(context)
        // Makes the screens again when they look different now.
        ThemeMode.apply()
        showThemes()
    }

    companion object {
        /** A small picture of a theme, with its name. */
        private fun themeCard(context: Context, name: String, dark: Boolean, black: Boolean, on: Boolean, onClick: () -> Unit): View {
            val colors = when {
                black -> Triple(0xFF000000.toInt(), 0xFF1C1D21.toInt(), 0xFFDDDDDD.toInt())
                dark -> Triple(0xFF141518.toInt(), 0xFF2C2E34.toInt(), 0xFFDDDDDD.toInt())
                else -> Triple(0xFFF2F2F4.toInt(), 0xFFFFFFFF.toInt(), 0xFF333333.toInt())
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(4), dp(4), dp(6))
                background = context.focusRing(16f)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(12), dp(10), dp(10))
                    background = context.shape(colors.first, 14f).also {
                        it.setStroke(dp(if (on) 3 else 1).coerceAtLeast(1), if (on) look.accent else look.line)
                    }
                    addView(View(context).apply {
                        background = context.shape(colors.third, 4f)
                        alpha = 0.75f
                    }, LinearLayout.LayoutParams(dp(44), dp(8)))
                    addView(View(context).apply { background = context.shape(colors.second, 7f) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(26)).also { it.topMargin = dp(9) })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(TextView(context).apply {
                    text = name
                    look(14f, if (on) look.accentText else look.ink, if (on) 650 else 500)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(7) })
                isSelected = on
                contentDescription = name
                setOnClickListener { onClick() }
            }
        }

        /** Android Debloater needs `adb` from a distro, any of them. */
        fun debloater(activity: TawcActivity, open: (Route) -> Unit) {
            val builtin = LauncherEntry.Builtin.DEBLOATER
            val all = Distros.now(activity).filter(::isTerminalReady)
            val app = activity.applicationContext
            (activity as androidx.lifecycle.LifecycleOwner).let { owner ->
                kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
                    val has = withContext(Dispatchers.IO) { all.filter { me.phie.tawc.debloat.DebloatLink.isInstalled(LauncherStore(app).rootfs(it.id)) } }
                    if (!owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@launch
                    // One that asks nothing, before one that is locked.
                    val inst = has.firstOrNull { DistroLock.allows(app, it) } ?: has.firstOrNull()
                    if (inst != null) {
                        EntryLauncher.launch(app, inst, LauncherEntry.builtin(app, builtin))
                        return@launch
                    }
                    val into = all.firstOrNull { it.id == me.phie.tawc.OpenDistro.resolve(all)?.id } ?: all.firstOrNull()
                    activity.ask(
                        activity.getString(R.string.set_debloater), activity.getString(R.string.set_debloater_needs),
                        activity.getString(R.string.distro_install), no = activity.getString(R.string.action_cancel),
                    ) { if (into != null) open(Route(Route.Kind.INSTALL_APPS, into.id, "android-debloater")) else open(Route(Route.Kind.SETUP)) }
                }
            }
        }

        /** The name of [ref], as its tile has it. */
        internal suspend fun browserName(context: Context, ref: DefaultBrowser.Ref): String {
            val inst = Distros.now(context).firstOrNull { it.id == ref.installId }
            val name = AppLists.of(ref.installId).value?.firstOrNull { it.id == ref.desktopId }?.name ?: withContext(Dispatchers.IO) {
                inst?.let { runCatching { LauncherEntry.find(context, it, ref.desktopId)?.name }.getOrNull() }
            } ?: ref.desktopId
            return if (Distros.now(context).size > 1 && inst != null) context.getString(R.string.run_in, name, DistroRegistry.displayLabel(inst)) else name
        }
    }
}

/** Asks Android for [permission], and helps when Android no longer asks. Make it with the page. */
internal class Permission(page: Page, name: String, private val permission: String, private val denied: Int, private val answer: (Boolean) -> Unit) {
    private val activity = page.activity
    private val launcher = page.asking(name, ActivityResultContracts.RequestPermission()) { ok -> if (ok) answer(true) else refused() }
    private var awaited = false

    fun ask() = launcher.launch(permission)

    /** The page is in front again: it may have been allowed in Android's settings. */
    fun back() {
        if (!awaited) return
        awaited = false
        answer(activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }

    private fun refused() {
        answer(false)
        if (activity.shouldShowRequestPermissionRationale(permission)) return Toast.makeText(activity, denied, Toast.LENGTH_LONG).show()
        // After two refusals Android answers for the user, without asking.
        activity.ask(activity.getString(denied), activity.getString(R.string.settings_permission_blocked), activity.getString(R.string.settings_permission_open)) {
            awaited = true
            activity.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        }
    }
}

/** Sound and the microphone (notes/audio.md). Devices count at once, the switch from the next start. */
class SoundPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var output: Row
    private lateinit var input: Row
    private lateinit var mic: Row
    private val micAsk = Permission(this, "mic", Manifest.permission.RECORD_AUDIO, R.string.settings_audio_mic_denied) { ok ->
        if (ok) {
            Settings.micEnabled = true
            Capture.refresh()
        }
        mic.checked = Settings.micEnabled
    }

    override fun create(): View {
        val scroll = column()
        scroll.add(topBar(str(R.string.set_sound)))
        output = context.row(str(R.string.sound_output)) { device(output, R.string.sound_output, AudioDevices.outputs(context), Settings.audioOutputDevice) { Settings.audioOutputDevice = it } }
        input = context.row(str(R.string.sound_input)) { device(input, R.string.sound_input, AudioDevices.inputs(context), Settings.audioInputDevice) { Settings.audioInputDevice = it } }
        mic = context.switchRow(str(R.string.settings_audio_mic), str(R.string.settings_audio_mic_detail), on = Settings.micEnabled) { on ->
            when {
                !on -> Settings.micEnabled = false
                AudioBridge.micPermitted(context) -> Settings.micEnabled = true
                else -> micAsk.ask()
            }
            Capture.refresh()
        }
        scroll.add(context.label(str(R.string.sound_section)))
        scroll.add(
            context.group(
                context.switchRow(str(R.string.settings_audio_enabled), str(R.string.sound_detail), on = Settings.audioEnabled) { on ->
                    Settings.audioEnabled = on
                    if (!on) AudioStack.stopAll()
                },
                output,
            ),
        )
        scroll.add(context.label(str(R.string.sound_mic_section)))
        scroll.add(context.group(mic, input))
        scroll.add(context.note(str(R.string.settings_audio_detail)).apply { setPadding(dp(6), dp(14), dp(6), 0) })
        return scroll
    }

    override fun onShow() {
        micAsk.back()
        output.value = name(AudioDevices.outputs(context), Settings.audioOutputDevice)
        input.value = name(AudioDevices.inputs(context), Settings.audioInputDevice)
    }

    private fun name(list: List<AudioDevices.Device>, key: String): String = when {
        key.isEmpty() -> str(R.string.settings_audio_device_default)
        else -> list.firstOrNull { it.key == key }?.label ?: str(R.string.settings_audio_device_absent)
    }

    /** The connected ones. A saved one that isn't stays listed, for next time. */
    private fun device(row: Row, title: Int, list: List<AudioDevices.Device>, now: String, set: (String) -> Unit) {
        val keys = (listOf("") + list.map { it.key } + now).distinct()
        context.pick(str(title), null, keys.map { name(list, it) to null }, keys.indexOf(now)) {
            set(keys[it])
            AudioBridge.applyRouting()
            row.value = name(list, keys[it])
        }
    }
}

/** Notifications of Linux apps in Android (notes/notifications.md). */
class NotificationsPage(host: PageHost, route: Route) : Page(host, route) {
    override fun create(): View {
        val scroll = column()
        scroll.add(topBar(str(R.string.set_notifications)))
        val keep = context.switchRow(str(R.string.settings_notifications_keep), str(R.string.settings_notifications_keep_detail), on = Settings.keepLinuxNotifications) {
            Settings.keepLinuxNotifications = it
            if (!it) LinuxNotifications.dropOrphans()
        }
        keep.isEnabled = Settings.linuxNotifications
        scroll.add(
            context.group(
                context.switchRow(str(R.string.settings_notifications_enabled), str(R.string.settings_notifications_detail), on = Settings.linuxNotifications) {
                    Settings.linuxNotifications = it
                    keep.isEnabled = it
                    SessionBus.notificationsChanged(it)
                    if (!it) LinuxNotifications.cancelAll()
                },
                keep,
                context.row(str(R.string.notifications_per_app), str(R.string.notifications_per_app_detail), go = true) {
                    activity.startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
                },
            ),
            10,
        )
        return scroll
    }
}

/** Which browser opens the links of Android's apps (notes/launcher.md "Default browser"). */
class LinksPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var scroll: PageColumn
    private val list by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }
    private val askBrowser: ActivityResultLauncher<Intent> = asks("browser", ActivityResultContracts.StartActivityForResult()) {
        actions.reportBrowser()
        show()
    }
    private val actions: TileActions = TileActions(activity, scope, { askBrowser.launch(it) }, null) {}
    private var found: List<Pair<Installation, List<LauncherEntry>>> = emptyList()

    override fun create(): View {
        scroll = column()
        scroll.add(topBar(str(R.string.set_links)))
        scroll.add(context.subtitle(str(R.string.links_sub)))
        scroll.add(list)
        return scroll
    }

    override fun onShow() {
        show()
        scope.launch {
            // A locked distro doesn't say what is in it.
            val open = Distros.now(context).filter { isTerminalReady(it) && DistroLock.allows(context, it) }
            found = withContext(Dispatchers.IO) {
                open.map { inst -> inst to runCatching { WebApp.browsers(LauncherEntry.list(context, inst)) }.getOrDefault(emptyList()) }
            }.filter { it.second.isNotEmpty() }
            show()
        }
    }

    private fun show() {
        val now = DefaultBrowser.current
        list.removeAllViews()
        fun add(view: View, top: Int = 0) = list.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(top) })
        add(context.group(context.radioRow(str(R.string.links_none), str(R.string.links_none_detail), now == null) {
            actions.unsetBrowser()
            show()
        }), 8)
        for ((inst, browsers) in found) {
            add(context.label(DistroRegistry.displayLabel(inst)))
            add(context.group(*browsers.map { b ->
                context.radioRow(b.name.ifEmpty { b.id }, null, now == DefaultBrowser.Ref(inst.id, b.id)) {
                    actions.setBrowser(inst.id, b)
                    show()
                }
            }.toTypedArray()))
        }
        val listed = found.any { (inst, browsers) -> browsers.any { DefaultBrowser.Ref(inst.id, it.id) == now } }
        if (now != null && !listed) scope.launch { add(context.group(context.radioRow(SettingsPage.browserName(context, now), str(R.string.links_now), true) {}), 14) }
        if (now != null && !DefaultBrowser.isAndroidDefault(context)) {
            DefaultBrowser.androidDefaultRequest(context)?.let { request ->
                add(context.note(str(R.string.links_android_asks)).apply { setPadding(dp(6), dp(14), dp(6), dp(10)) })
                add(context.button(str(R.string.links_android_open)) { askBrowser.launch(request) })
            }
        }
    }
}

/** The password that locks distros and apps on a device without a screen lock (notes/launcher.md "Lock"). */
class LockPasswordPage(host: PageHost, route: Route) : Page(host, route) {
    private lateinit var state: Row

    override fun create(): View {
        val scroll = column()
        scroll.add(topBar(str(R.string.set_lock_password)))
        scroll.add(context.subtitle(str(R.string.lock_password_detail)))
        state = context.row(str(R.string.set_lock_password), icon = R.drawable.sym_password) { choose() }
        scroll.add(context.group(state), 10)
        return scroll
    }

    override fun onShow() {
        val set = LockPassword(context).isSet
        state.title = str(if (set) R.string.lock_password_change else R.string.lock_password_new)
        state.detail = str(if (set) R.string.set_lock_set else R.string.set_lock_not_set)
    }

    private fun choose() {
        var old: String? = null
        fun go() = LockPasswordDialog.choose(activity, old = old) { onShow() }
        // Nobody else's to set or change, also from another device. Without any lock there is nothing to ask for yet.
        if (!LockPassword(context).isSet && !DistroLock.hasScreenLock(context)) return go()
        DistroLock.authenticate(activity, str(R.string.lock_password_title), typed = { old = it }) { ok -> if (ok) go() }
    }
}

/** What only helps to find out why something doesn't work. */
class TroubleshootingPage(host: PageHost, route: Route) : Page(host, route) {
    override fun create(): View {
        val scroll = column()
        scroll.add(topBar(str(R.string.set_troubleshooting)))
        scroll.add(
            context.group(
                context.switchRow(str(R.string.settings_xwayland), str(R.string.trouble_xwayland), on = Settings.xwayland) {
                    Settings.xwayland = it
                    NativeBridge.nativeSetXwaylandEnabled(it)
                },
                // In release builds too: it shows which window misses the GPU.
                context.switchRow(str(R.string.trouble_tint), str(R.string.trouble_tint_detail), on = Settings.tintBuffersByType) {
                    Settings.tintBuffersByType = it
                    NativeBridge.nativeSetTintBuffersByType(it)
                },
            ),
            10,
        )
        return scroll
    }
}

class AboutPage(host: PageHost, route: Route) : Page(host, route) {
    private val checkNow: Row by lazy {
        context.row(str(R.string.update_now)) {
            val newer = Updates.found.value
            if (newer != null) activity.startActivity(InstallApkActivity.ofUpdate(activity)) else check()
        }
    }

    private fun check() {
        checkNow.isEnabled = false
        checkNow.detail = str(R.string.update_checking)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Updates.check() } }
            checkNow.isEnabled = true
            // A newer one shows by itself.
            if (Updates.found.value == null) checkNow.detail = str(if (result.isSuccess) R.string.update_none else R.string.update_failed)
        }
    }

    override fun create(): View {
        val scroll = column()
        scroll.add(topBar(str(R.string.set_about)))
        scroll.add(
            context.group(
                // The README asks for it in bug reports.
                context.row(str(R.string.about_version), "${BuildConfig.VERSION_NAME}, ${BuildConfig.APPLICATION_ID}") {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        ?.setPrimaryClip(android.content.ClipData.newPlainText("TAWC", "${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME}"))
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
                },
                if (Updates.exist) context.switchRow(str(R.string.update_check), str(R.string.update_check_detail), on = Settings.checkForUpdates) {
                    Settings.checkForUpdates = it
                    Updates.onSetting()
                } else null,
                if (Updates.exist) checkNow else null,
                context.row(str(R.string.settings_about_licenses), str(R.string.about_licenses_detail), go = true) {
                    activity.startActivity(Intent(activity, LicensesActivity::class.java))
                },
            ),
            10,
        )
        follow(Updates.found) { newer ->
            checkNow.title = if (newer == null) str(R.string.update_now) else str(R.string.update_available, newer.version)
            if (newer != null) checkNow.detail = str(R.string.apk_update)
        }
        return scroll
    }
}
