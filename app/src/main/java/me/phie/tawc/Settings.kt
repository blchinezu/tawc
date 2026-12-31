package me.phie.tawc

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import me.phie.tawc.levels.Everywhere
import androidx.core.content.edit

/**
 * Process-global settings facade. Production uses [SharedPreferences];
 * integration tests can swap in an in-memory store with factory defaults.
 *
 * Initialised once from [TawcApplication.onCreate] so non-Activity code
 * (e.g. [me.phie.tawc.install.RootfsEnv], which runs on the broker
 * thread without a Context) can read settings without threading a
 * Context through every call site.
 *
 * Enum-like persisted settings (e.g. [GraphicsBackend]) keep their
 * wire-format key in code so adding a new variant later doesn't break
 * installs that already chose one of the existing values.
 */
object Settings {
    private const val PREFS_NAME = "tawc-settings"
    private const val KEY_GRAPHICS_BACKEND = "graphics_backend"
    private const val KEY_TINT_BUFFERS_BY_TYPE = "tint_buffers_by_type"
    /** Until 1.60.6, with a fixed default of [DEFAULT_OUTPUT_SCALE]. */
    private const val KEY_OLD_OUTPUT_SCALE = "output_scale"
    private const val KEY_GUI_SCALE = "gui_scale"
    private const val KEY_EXTERNAL_GUI_SCALE = "gui_scale_external"
    private const val KEY_DESK_GUI_SCALE = "gui_scale_keyboard_mouse"
    private const val KEY_DESK_FULLSCREEN = "fullscreen_keyboard_mouse"
    private const val KEY_OUTPUT_REFRESH_MHZ = "output_refresh_mhz"
    private const val KEY_TERMINAL_SCALE = "terminal_scale"
    private const val KEY_KEYBOARD_BUTTON_OPACITY = "keyboard_button_opacity"
    /** The floating keyboard button's opacity, in percent. */
    const val DEFAULT_KEYBOARD_BUTTON_OPACITY = 75
    const val MIN_KEYBOARD_BUTTON_OPACITY = 20
    private const val KEY_XWAYLAND = "xwayland"
    private const val KEY_POINTER_EMULATION = "pointer_emulation"
    private const val KEY_PEN_AS_MOUSE = "pen_as_mouse"
    private const val KEY_OPEN_DISTRO = "open_distro"
    private const val KEY_DEFAULT_BROWSER = "default_browser"
    private const val KEY_REMOTE_RELAY = "remote_relay"
    private const val KEY_REMOTE_IDLE_CLOSE = "remote_idle_close"
    private const val KEY_REMOTE_MODE = "remote_mode"
    private const val KEY_REMOTE_LOGIN = "remote_login"
    private const val KEY_REMOTE_KEY_USER = "remote_key_user"
    private const val KEY_REMOTE_PASTED_KEY = "remote_pasted_key"
    private const val KEY_PIN_LOOK = "pin_look"
    private const val KEY_AUDIO_ENABLED = "audio_enabled"
    private const val KEY_AUDIO_OUTPUT_DEVICE = "audio_output_device"
    private const val KEY_MIC_ENABLED = "mic_enabled"
    private const val KEY_AUDIO_INPUT_DEVICE = "audio_input_device"
    private const val KEY_CAMERA_ENABLED = "camera_enabled"
    private const val KEY_LINUX_NOTIFICATIONS = "linux_notifications"
    private const val KEY_KEEP_LINUX_NOTIFICATIONS = "keep_linux_notifications"
    private const val KEY_SYNC_OVER_MOBILE = "sync_over_mobile"
    private const val KEY_CHECK_FOR_UPDATES = "check_for_updates"
    private const val KEY_SKIP_INSTALL_CHECK = "skip_install_check"
    private const val KEY_APPEARANCE = "appearance"
    private const val KEY_DARK_IS_BLACK = "dark_is_black"
    private const val KEY_EVERYWHERE = "everywhere"
    private const val KEY_APP_PICKER_PENDING = "app_picker_pending"
    private const val KEY_PROVEN_MICE = "proven_mice"

    const val MIN_OUTPUT_SCALE = 0.5f
    const val MAX_OUTPUT_SCALE = 4.0f
    const val OUTPUT_SCALE_STEP = 0.25f
    /** Where the display's own ([GuiScale.automatic]) isn't known, and in test mode. */
    const val DEFAULT_OUTPUT_SCALE = 2.0f
    const val MIN_TERMINAL_SCALE = 0.5f
    const val MAX_TERMINAL_SCALE = 2.0f
    const val TERMINAL_SCALE_STEP = 0.1f
    const val DEFAULT_TERMINAL_SCALE = 1.0f
    const val DEFAULT_REMOTE_RELAY = "https://sshyeet.com"
    const val REMOTE_IDLE_SECONDS = 5 * 60L
    const val REMOTE_MODE_LOCAL = "local"
    const val REMOTE_MODE_RELAY = "relay"
    const val REMOTE_LOGIN_SECRET = "secret"
    const val REMOTE_LOGIN_PASTE = "paste"
    val DEFAULT_TINT_BUFFERS_BY_TYPE = BuildConfig.TINT_BUFFERS_BY_TYPE_DEFAULT

    private interface Store {
        var graphicsBackend: GraphicsBackend
        var tintBuffersByType: Boolean
        var guiScale: Float?
        var externalGuiScale: Float?
        var deskGuiScale: Float?
        var deskFullscreen: DeskFullscreen
        var outputRefreshMhz: Int
        var terminalScale: Float
        var keyboardButtonOpacity: Int
        var xwayland: Boolean
        var pointerEmulation: PointerEmulation
        var penAsMouse: Boolean
        var openDistroId: String?
        var defaultBrowser: String?
        var remoteRelay: String
        var remoteIdleClose: Boolean
        var remoteMode: String
        var remoteLogin: String
        var remoteKeyUser: String
        var remotePastedKey: String
        var pinLook: Int
        var audioEnabled: Boolean
        var audioOutputDevice: String
        var micEnabled: Boolean
        var audioInputDevice: String
        var cameraEnabled: Boolean
        var linuxNotifications: Boolean
        var keepLinuxNotifications: Boolean
        var syncOverMobile: Boolean
        var checkForUpdates: Boolean
        var skipInstallCheck: Boolean
        var appearance: Appearance
        var darkIsBlack: Boolean
        var everywhere: Everywhere
        var appPickerPending: Set<String>
        var provenMice: Set<String>
        val sessionBus: Boolean
        val batterySaving: Boolean
    }

    private class SharedPreferencesStore(private val prefs: SharedPreferences) : Store {
        override var graphicsBackend: GraphicsBackend
            get() {
                val raw = prefs.getString(KEY_GRAPHICS_BACKEND, null)
                return GraphicsBackend.fromKeyOrDefault(raw)
            }
            set(value) {
                prefs.edit { putString(KEY_GRAPHICS_BACKEND, value.key) }
            }

        override var tintBuffersByType: Boolean
            get() = prefs.getBoolean(KEY_TINT_BUFFERS_BY_TYPE, DEFAULT_TINT_BUFFERS_BY_TYPE)
            set(value) {
                prefs.edit { putBoolean(KEY_TINT_BUFFERS_BY_TYPE, value) }
            }

        init {
            if (prefs.contains(KEY_OLD_OUTPUT_SCALE)) {
                val old = snapOutputScale(prefs.getFloat(KEY_OLD_OUTPUT_SCALE, DEFAULT_OUTPUT_SCALE))
                prefs.edit {
                    remove(KEY_OLD_OUTPUT_SCALE)
                    chosenBefore(old)?.let { putFloat(KEY_GUI_SCALE, it) }
                }
            }
        }

        private fun scale(key: String): Float? =
            if (prefs.contains(key)) snapOutputScale(prefs.getFloat(key, DEFAULT_OUTPUT_SCALE)) else null

        private fun setScale(key: String, value: Float?) =
            prefs.edit { if (value == null) remove(key) else putFloat(key, value) }

        override var guiScale: Float?
            get() = scale(KEY_GUI_SCALE)
            set(value) = setScale(KEY_GUI_SCALE, value)
        override var externalGuiScale: Float?
            get() = scale(KEY_EXTERNAL_GUI_SCALE)
            set(value) = setScale(KEY_EXTERNAL_GUI_SCALE, value)
        override var deskGuiScale: Float?
            get() = if (prefs.getFloat(KEY_DESK_GUI_SCALE, 0f) == GuiScale.OFF) GuiScale.OFF else scale(KEY_DESK_GUI_SCALE)
            set(value) = setScale(KEY_DESK_GUI_SCALE, value)
        override var deskFullscreen: DeskFullscreen
            get() = DeskFullscreen.fromKeyOrNull(prefs.getString(KEY_DESK_FULLSCREEN, null)) ?: DeskFullscreen.DEFAULT
            set(value) {
                prefs.edit { putString(KEY_DESK_FULLSCREEN, value.key) }
            }
        override var outputRefreshMhz: Int
            get() = prefs.getInt(KEY_OUTPUT_REFRESH_MHZ, 0)
            set(value) {
                prefs.edit { putInt(KEY_OUTPUT_REFRESH_MHZ, value) }
            }
        override var terminalScale: Float
            get() = snapTerminalScale(prefs.getFloat(KEY_TERMINAL_SCALE, DEFAULT_TERMINAL_SCALE))
            set(value) {
                prefs.edit { putFloat(KEY_TERMINAL_SCALE, snapTerminalScale(value)) }
            }
        override var keyboardButtonOpacity: Int
            get() = prefs.getInt(KEY_KEYBOARD_BUTTON_OPACITY, DEFAULT_KEYBOARD_BUTTON_OPACITY)
            set(value) {
                prefs.edit { putInt(KEY_KEYBOARD_BUTTON_OPACITY, value) }
            }

        override var xwayland: Boolean
            get() = prefs.getBoolean(KEY_XWAYLAND, true)
            set(value) {
                prefs.edit { putBoolean(KEY_XWAYLAND, value) }
            }

        override var pointerEmulation: PointerEmulation
            get() = PointerEmulation.fromKeyOrNull(prefs.getString(KEY_POINTER_EMULATION, null))
                ?: PointerEmulation.DEFAULT
            set(value) {
                prefs.edit { putString(KEY_POINTER_EMULATION, value.key) }
            }

        override var penAsMouse: Boolean
            get() = prefs.getBoolean(KEY_PEN_AS_MOUSE, true)
            set(value) {
                prefs.edit { putBoolean(KEY_PEN_AS_MOUSE, value) }
            }

        override var openDistroId: String?
            get() = prefs.getString(KEY_OPEN_DISTRO, null)
            set(value) {
                prefs.edit { if (value == null) remove(KEY_OPEN_DISTRO) else putString(KEY_OPEN_DISTRO, value) }
            }

        override var defaultBrowser: String?
            get() = prefs.getString(KEY_DEFAULT_BROWSER, null)
            set(value) {
                prefs.edit { if (value == null) remove(KEY_DEFAULT_BROWSER) else putString(KEY_DEFAULT_BROWSER, value) }
            }

        override var remoteRelay: String
            get() = prefs.getString(KEY_REMOTE_RELAY, null) ?: DEFAULT_REMOTE_RELAY
            set(value) {
                prefs.edit { putString(KEY_REMOTE_RELAY, value) }
            }

        override var remoteIdleClose: Boolean
            get() = prefs.getBoolean(KEY_REMOTE_IDLE_CLOSE, true)
            set(value) {
                prefs.edit { putBoolean(KEY_REMOTE_IDLE_CLOSE, value) }
            }

        override var remoteMode: String
            get() = prefs.getString(KEY_REMOTE_MODE, null) ?: REMOTE_MODE_LOCAL
            set(value) {
                prefs.edit { putString(KEY_REMOTE_MODE, value) }
            }

        override var remoteLogin: String
            get() = prefs.getString(KEY_REMOTE_LOGIN, null) ?: REMOTE_LOGIN_SECRET
            set(value) {
                prefs.edit { putString(KEY_REMOTE_LOGIN, value) }
            }

        override var remoteKeyUser: String
            get() = prefs.getString(KEY_REMOTE_KEY_USER, null) ?: ""
            set(value) {
                prefs.edit { putString(KEY_REMOTE_KEY_USER, value) }
            }

        override var remotePastedKey: String
            get() = prefs.getString(KEY_REMOTE_PASTED_KEY, null) ?: ""
            set(value) {
                prefs.edit { putString(KEY_REMOTE_PASTED_KEY, value) }
            }

        override var pinLook: Int
            get() = prefs.getInt(KEY_PIN_LOOK, 0)
            set(value) {
                prefs.edit { putInt(KEY_PIN_LOOK, value) }
            }

        override var audioEnabled: Boolean
            get() = prefs.getBoolean(KEY_AUDIO_ENABLED, true)
            set(value) {
                prefs.edit { putBoolean(KEY_AUDIO_ENABLED, value) }
            }

        override var audioOutputDevice: String
            get() = prefs.getString(KEY_AUDIO_OUTPUT_DEVICE, null) ?: ""
            set(value) {
                prefs.edit { putString(KEY_AUDIO_OUTPUT_DEVICE, value) }
            }

        override var micEnabled: Boolean
            get() = prefs.getBoolean(KEY_MIC_ENABLED, true)
            set(value) {
                prefs.edit { putBoolean(KEY_MIC_ENABLED, value) }
            }

        override var audioInputDevice: String
            get() = prefs.getString(KEY_AUDIO_INPUT_DEVICE, null) ?: ""
            set(value) {
                prefs.edit { putString(KEY_AUDIO_INPUT_DEVICE, value) }
            }

        override var cameraEnabled: Boolean
            get() = prefs.getBoolean(KEY_CAMERA_ENABLED, true)
            set(value) {
                prefs.edit { putBoolean(KEY_CAMERA_ENABLED, value) }
            }

        override var linuxNotifications: Boolean
            get() = prefs.getBoolean(KEY_LINUX_NOTIFICATIONS, true)
            set(value) {
                prefs.edit { putBoolean(KEY_LINUX_NOTIFICATIONS, value) }
            }

        override var syncOverMobile: Boolean
            get() = prefs.getBoolean(KEY_SYNC_OVER_MOBILE, false)
            set(value) {
                prefs.edit { putBoolean(KEY_SYNC_OVER_MOBILE, value) }
            }

        override var checkForUpdates: Boolean
            get() = prefs.getBoolean(KEY_CHECK_FOR_UPDATES, true)
            set(value) {
                prefs.edit { putBoolean(KEY_CHECK_FOR_UPDATES, value) }
            }

        override var skipInstallCheck: Boolean
            get() = prefs.getBoolean(KEY_SKIP_INSTALL_CHECK, true)
            set(value) {
                prefs.edit { putBoolean(KEY_SKIP_INSTALL_CHECK, value) }
            }

        override var keepLinuxNotifications: Boolean
            get() = prefs.getBoolean(KEY_KEEP_LINUX_NOTIFICATIONS, false)
            set(value) {
                prefs.edit { putBoolean(KEY_KEEP_LINUX_NOTIFICATIONS, value) }
            }

        override var appearance: Appearance
            get() = Appearance.fromKey(prefs.getString(KEY_APPEARANCE, null))
            set(value) {
                prefs.edit { putString(KEY_APPEARANCE, value.key) }
            }

        override var darkIsBlack: Boolean
            get() = prefs.getBoolean(KEY_DARK_IS_BLACK, false)
            set(value) {
                prefs.edit { putBoolean(KEY_DARK_IS_BLACK, value) }
            }

        @Volatile private var everywhereNow: Everywhere? = null
        override var everywhere: Everywhere
            get() = everywhereNow ?: Everywhere.parse(prefs.getString(KEY_EVERYWHERE, null)).also { everywhereNow = it }
            set(value) {
                everywhereNow = value
                prefs.edit { putString(KEY_EVERYWHERE, value.toJson().toString()) }
            }

        override var appPickerPending: Set<String>
            get() = prefs.getStringSet(KEY_APP_PICKER_PENDING, null)?.toSet() ?: emptySet()
            set(value) {
                prefs.edit { putStringSet(KEY_APP_PICKER_PENDING, value) }
            }
        override var provenMice: Set<String>
            get() = prefs.getStringSet(KEY_PROVEN_MICE, null)?.toSet() ?: emptySet()
            set(value) {
                prefs.edit { putStringSet(KEY_PROVEN_MICE, value) }
            }

        override val sessionBus: Boolean get() = true
        override val batterySaving: Boolean get() = true
    }

    private class TestStore : Store {
        @Volatile override var graphicsBackend: GraphicsBackend = GraphicsBackend.DEFAULT
        @Volatile override var tintBuffersByType: Boolean = DEFAULT_TINT_BUFFERS_BY_TYPE
        // Fixed: tests expect the same sizes on every device.
        @Volatile override var guiScale: Float? = DEFAULT_OUTPUT_SCALE
        @Volatile override var externalGuiScale: Float? = null
        // Off, too: they may have a keyboard and mouse.
        @Volatile override var deskGuiScale: Float? = GuiScale.OFF
        @Volatile override var deskFullscreen: DeskFullscreen = DeskFullscreen.OFF
        @Volatile override var outputRefreshMhz: Int = 0
        @Volatile override var terminalScale: Float = DEFAULT_TERMINAL_SCALE
            set(value) { field = snapTerminalScale(value) }
        @Volatile override var keyboardButtonOpacity: Int = DEFAULT_KEYBOARD_BUTTON_OPACITY
        @Volatile override var xwayland: Boolean = true
        @Volatile override var pointerEmulation: PointerEmulation = PointerEmulation.DEFAULT
        @Volatile override var penAsMouse: Boolean = true
        @Volatile override var openDistroId: String? = null
        @Volatile override var defaultBrowser: String? = null
        @Volatile override var remoteRelay: String = DEFAULT_REMOTE_RELAY
        @Volatile override var remoteIdleClose: Boolean = true
        @Volatile override var remoteMode: String = REMOTE_MODE_LOCAL
        @Volatile override var remoteLogin: String = REMOTE_LOGIN_SECRET
        @Volatile override var remoteKeyUser: String = ""
        @Volatile override var remotePastedKey: String = ""
        @Volatile override var pinLook: Int = 0
        // Off in tests: the audio stack is extra guest processes that
        // process-count and cleanup tests would trip over.
        @Volatile override var audioEnabled: Boolean = false
        @Volatile override var audioOutputDevice: String = ""
        @Volatile override var micEnabled: Boolean = false
        @Volatile override var audioInputDevice: String = ""
        @Volatile override var cameraEnabled: Boolean = false
        // Off in tests, like audio.
        @Volatile override var linuxNotifications: Boolean = false
        @Volatile override var keepLinuxNotifications: Boolean = false
        @Volatile override var syncOverMobile: Boolean = false
        // Off in tests: it asks GitHub.
        @Volatile override var checkForUpdates: Boolean = false
        @Volatile override var skipInstallCheck: Boolean = true
        @Volatile override var appearance: Appearance = Appearance.FOLLOW
        @Volatile override var darkIsBlack: Boolean = false
        @Volatile override var everywhere: Everywhere = Everywhere()
        // Never set in tests: the picker would open over test screens.
        override var appPickerPending: Set<String>
            get() = emptySet()
            set(@Suppress("UNUSED_PARAMETER") value) {}
        @Volatile override var provenMice: Set<String> = emptySet()
        // Off in tests, until one asks for it: an extra guest process
        // process-count tests would trip over.
        @Volatile override var sessionBus: Boolean = false
        // Tests look at programs behind other windows.
        override val batterySaving: Boolean get() = false
    }

    @Volatile private var store: Store? = null

    /** Called from [TawcApplication.onCreate]. Idempotent. */
    fun init(context: Context) {
        if (store == null) {
            store = SharedPreferencesStore(context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
        }
    }

    private fun requireStore(): Store =
        store ?: error("Settings.init(context) was not called — see TawcApplication.onCreate")

    /**
     * Swap all settings reads/writes to in-memory factory defaults. Debug
     * broker tests use this so no persisted user setting can leak into a
     * test, and no test mutation can survive app process death.
     */
    fun enterTestMode() {
        requireStore()
        store = TestStore()
    }

    /** Test mode only: turn [sessionBus] on or off. False outside it. */
    fun setSessionBusForTest(on: Boolean): Boolean {
        val test = store as? TestStore ?: return false
        test.sessionBus = on
        return true
    }

    var graphicsBackend: GraphicsBackend
        get() = requireStore().graphicsBackend
        set(value) { requireStore().graphicsBackend = value }

    /**
     * Whether the compositor tints surfaces by buffer type so the
     * fallback path is visually obvious — today this means SHM
     * surfaces get a magenta wash. Debug builds default on; release
     * builds default off. Read live by the renderer (no restart
     * required).
     */
    var tintBuffersByType: Boolean
        get() = requireStore().tintBuffersByType
        set(value) { requireStore().tintBuffersByType = value }

    /**
     * Physical pixels per Wayland logical pixel on the main screen, unless
     * a distro or app has its own; null: automatic ([GuiScale]). Snapped, so
     * the UI, broker, and compositor all speak the same 0.25x grid.
     */
    var guiScale: Float?
        get() = requireStore().guiScale
        set(value) { requireStore().guiScale = value?.let(::snapOutputScale) }

    /** [guiScale] for windows on a monitor or TV. */
    var externalGuiScale: Float?
        get() = requireStore().externalGuiScale
        set(value) { requireStore().externalGuiScale = value?.let(::snapOutputScale) }

    /** The one of the main screen while a [KeyboardAndMouse] are connected,
     *  or [GuiScale.OFF]: as without them. Null: automatic, one step smaller. */
    var deskGuiScale: Float?
        get() = requireStore().deskGuiScale
        set(value) { requireStore().deskGuiScale = value?.let { if (it == GuiScale.OFF) it else snapOutputScale(it) } }

    /** Whether windows fill the screen while they are connected, unless a
     *  distro or app has its own. */
    var deskFullscreen: DeskFullscreen
        get() = requireStore().deskFullscreen
        set(value) { requireStore().deskFullscreen = value }

    fun guiScaleFor(screen: Screen): Float? = if (screen.external) externalGuiScale else guiScale

    /** The app-wide GUI scale of the main screen, which the compositor knows
     *  for every window without one of its own. */
    val outputScale: Float
        get() {
            val usual = guiScale ?: Screens.main().automatic
            return if (KeyboardAndMouse.connected.value) GuiScale.withKeyboardAndMouse(usual, deskGuiScale) else usual
        }

    /**
     * Display refresh rate (mHz) a `CompositorActivity` last resolved; 0
     * until one has. Persisted so the compositor's first `wl_output.mode`
     * is right: only an Activity can read the display's modes.
     */
    var outputRefreshMhz: Int
        get() = requireStore().outputRefreshMhz
        set(value) { requireStore().outputRefreshMhz = value }

    /** Multiplier on the terminal's sp text size (so it also follows system font size). */
    var terminalScale: Float
        get() = requireStore().terminalScale
        set(value) { requireStore().terminalScale = snapTerminalScale(value) }

    /** The floating keyboard button's opacity in percent ([MIN_KEYBOARD_BUTTON_OPACITY] to 100). */
    var keyboardButtonOpacity: Int
        get() = requireStore().keyboardButtonOpacity.coerceIn(MIN_KEYBOARD_BUTTON_OPACITY, 100)
        set(value) { requireStore().keyboardButtonOpacity = value.coerceIn(MIN_KEYBOARD_BUTTON_OPACITY, 100) }

    /**
     * Enable the compositor-owned Xwayland server for X11 applications.
     * Toggled live: disabling drops the current Xwayland process and
     * enabling starts a fresh one without restarting the compositor.
     */
    var xwayland: Boolean
        get() = requireStore().xwayland
        set(value) { requireStore().xwayland = value }

    /** What touch does to `wl_pointer` (notes/input.md "Pointer emulation"). */
    var pointerEmulation: PointerEmulation
        get() = requireStore().pointerEmulation
        set(value) { requireStore().pointerEmulation = value }

    /** The pen drives the mouse pointer instead of touch (notes/input.md "Pen"). */
    var penAsMouse: Boolean
        get() = requireStore().penAsMouse
        set(value) { requireStore().penAsMouse = value }

    /**
     * Install id the home screen shows. May be stale (uninstalled);
     * read it through [OpenDistro.resolve], not directly.
     */
    var openDistroId: String?
        get() = requireStore().openDistroId
        set(value) { requireStore().openDistroId = value }

    /** The browser for links from Android, as `<install id>/<entry id>`;
     *  see [me.phie.tawc.launcher.DefaultBrowser]. */
    var defaultBrowser: String?
        get() = requireStore().defaultBrowser
        set(value) { requireStore().defaultBrowser = value }

    /** Remote access relay base URL (the start screen's field). */
    var remoteRelay: String
        get() = requireStore().remoteRelay
        set(value) { requireStore().remoteRelay = value }

    /** Remote access: close after [REMOTE_IDLE_SECONDS] with no connection. */
    var remoteIdleClose: Boolean
        get() = requireStore().remoteIdleClose
        set(value) { requireStore().remoteIdleClose = value }

    /** Remote access: [REMOTE_MODE_LOCAL] or [REMOTE_MODE_RELAY]. */
    var remoteMode: String
        get() = requireStore().remoteMode
        set(value) { requireStore().remoteMode = value }

    /** Remote access login: [REMOTE_LOGIN_SECRET], [REMOTE_LOGIN_PASTE], or
     *  a [me.phie.tawc.remote.KeyHost] key. */
    var remoteLogin: String
        get() = requireStore().remoteLogin
        set(value) { requireStore().remoteLogin = value }

    /** Remote access: the code-host username whose keys may log in. */
    var remoteKeyUser: String
        get() = requireStore().remoteKeyUser
        set(value) { requireStore().remoteKeyUser = value }

    /** Remote access: pasted public key(s). */
    var remotePastedKey: String
        get() = requireStore().remotePastedKey
        set(value) { requireStore().remotePastedKey = value }

    /** How the home screen icons were drawn last ([me.phie.tawc.launcher.EntryShortcuts.redrawPins]). */
    var pinLook: Int
        get() = requireStore().pinLook
        set(value) { requireStore().pinLook = value }

    /**
     * Run the audio stack (PipeWire bridged to Android, notes/audio.md)
     * while a Linux app or terminal is open.
     */
    var audioEnabled: Boolean
        get() = requireStore().audioEnabled
        set(value) { requireStore().audioEnabled = value }

    /** [me.phie.tawc.audio.AudioDevices] key of the output; "" = Android's default. */
    var audioOutputDevice: String
        get() = requireStore().audioOutputDevice
        set(value) { requireStore().audioOutputDevice = value }

    /**
     * Let Linux apps record from the microphone. On until the user says no;
     * Android's permission is asked for when an app first records
     * ([me.phie.tawc.session.Capture]).
     */
    var micEnabled: Boolean
        get() = requireStore().micEnabled
        set(value) { requireStore().micEnabled = value }

    /** [me.phie.tawc.audio.AudioDevices] key of the microphone; "" = Android's default. */
    var audioInputDevice: String
        get() = requireStore().audioInputDevice
        set(value) { requireStore().audioInputDevice = value }

    /** Serve cameras to Linux apps as /dev/video* (notes/camera.md). As [micEnabled]. */
    var cameraEnabled: Boolean
        get() = requireStore().cameraEnabled
        set(value) { requireStore().cameraEnabled = value }

    /** Show the distros' notifications in Android (notes/notifications.md). */
    var linuxNotifications: Boolean
        get() = requireStore().linuxNotifications
        set(value) { requireStore().linuxNotifications = value }

    /** Apps from other devices install over mobile data without a question; roaming always asks (notes/sync.md). */
    var syncOverMobile: Boolean
        get() = requireStore().syncOverMobile
        set(value) { requireStore().syncOverMobile = value }

    /** Ask GitHub for a newer TAWC when its home opens (notes/apk-install.md). */
    var checkForUpdates: Boolean
        get() = requireStore().checkForUpdates
        set(value) { requireStore().checkForUpdates = value }

    /** Google's Play Protect doesn't look at the apps TAWC installs (notes/apk-install.md). */
    var skipInstallCheck: Boolean
        get() = requireStore().skipInstallCheck
        set(value) { requireStore().skipInstallCheck = value }

    /** Keep Linux notifications after their distro stops; a tap restarts the app. */
    var keepLinuxNotifications: Boolean
        get() = requireStore().keepLinuxNotifications
        set(value) { requireStore().keepLinuxNotifications = value }

    /** Light, dark or black for TAWC's screens and its Linux apps (notes/appearance.md). */
    var appearance: Appearance
        get() = requireStore().appearance
        set(value) { requireStore().appearance = value }

    /** While Android's mode is followed: black instead of dark. */
    var darkIsBlack: Boolean
        get() = requireStore().darkIsBlack
        set(value) { requireStore().darkIsBlack = value }

    /** What all programs do unless their distro or they themselves say
     *  otherwise, of what has no setting of its own here (notes/levels.md). */
    var everywhere: Everywhere
        get() = store?.everywhere ?: Everywhere()
        set(value) { requireStore().everywhere = value }

    /** Fresh installs whose app picker hasn't opened yet (notes/app-installer.md). */
    var appPickerPending: Set<String>
        get() = requireStore().appPickerPending
        set(value) { requireStore().appPickerPending = value }

    /** Descriptors of input devices with a keyboard whose mouse is real ([KeyboardAndMouse]). */
    var provenMice: Set<String>
        get() = requireStore().provenMice
        set(value) { requireStore().provenMice = value }

    /**
     * Run a session bus per distro (notifications, the appearance
     * portal, GNOME apps' settings). Always, except in test mode.
     */
    val sessionBus: Boolean
        get() = store?.sessionBus == true

    /** Whether hidden Linux apps are throttled, paused and closed as their
     *  distro says ([me.phie.tawc.battery.AppPower]). Not in test mode. */
    val batterySaving: Boolean
        get() = store?.batterySaving == true

    /** Light / dark / black: follow Android, or force one. For Linux programs black is dark. */
    enum class Appearance(val key: String) {
        FOLLOW("follow"),
        LIGHT("light"),
        DARK("dark"),
        BLACK("black");

        companion object {
            fun fromKey(key: String?): Appearance = entries.firstOrNull { it.key == key } ?: FOLLOW
        }
    }

    /** [guiScale] for a scale saved until 1.60.6: 2.0 was the default, so
     *  automatic takes its place. Any other was the user's. */
    internal fun chosenBefore(scale: Float): Float? = scale.takeIf { it != DEFAULT_OUTPUT_SCALE }

    fun snapOutputScale(value: Float): Float {
        if (!value.isFinite()) return DEFAULT_OUTPUT_SCALE
        val clamped = value.coerceIn(MIN_OUTPUT_SCALE, MAX_OUTPUT_SCALE)
        val steps = ((clamped - MIN_OUTPUT_SCALE) / OUTPUT_SCALE_STEP).toIntWithRound()
        return MIN_OUTPUT_SCALE + steps * OUTPUT_SCALE_STEP
    }

    fun formatOutputScale(value: Float): String {
        return String.format(java.util.Locale.US, "%.2f", snapOutputScale(value))
    }

    fun snapTerminalScale(value: Float): Float {
        if (!value.isFinite()) return DEFAULT_TERMINAL_SCALE
        val clamped = value.coerceIn(MIN_TERMINAL_SCALE, MAX_TERMINAL_SCALE)
        val steps = ((clamped - MIN_TERMINAL_SCALE) / TERMINAL_SCALE_STEP).toIntWithRound()
        return MIN_TERMINAL_SCALE + steps * TERMINAL_SCALE_STEP
    }

    fun formatTerminalScale(value: Float): String {
        return String.format(java.util.Locale.US, "%.1f", snapTerminalScale(value))
    }

    private fun Float.toIntWithRound(): Int =
        kotlin.math.floor(this + 0.5f).toInt()
}

/**
 * GPU driver path used by the in-rootfs Wayland clients.
 *
 * Stored as a string so additional options (software rendering,
 * future bridges, …) can be added without breaking already-saved
 * preferences.
 */
/**
 * What touchscreen input does to `wl_pointer`; see notes/input.md
 * ("Pointer emulation"). [ordinal] is the JNI encoding, matching
 * `pointer_emulation::Mode::from_index` — keep the order.
 */
enum class PointerEmulation(val key: String) {
    /** `wl_touch` only. */
    NONE("none"),

    /** `wl_touch`, and the pointer (no buttons) follows the finger. */
    HOVER("hover"),

    /** No `wl_touch`: taps click, drags hold the left button, a long
     *  press right-clicks. */
    FULL("full");

    companion object {
        val DEFAULT = HOVER

        fun fromKeyOrNull(key: String?): PointerEmulation? = entries.firstOrNull { it.key == key }
    }
}

enum class GraphicsBackend(val key: String, val displayName: String) {
    /**
     * Today's default: load the Android vendor GPU blob into the
     * chroot via libhybris. Lowest overhead (no IPC), but tied to
     * the libhybris stack's per-vendor quirks.
     */
    LIBHYBRIS("libhybris", "libhybris"),

    /**
     * Distro Mesa + Zink (Gallium driver translating GL/GLES to
     * Vulkan), with libhybris's Vulkan as the only ICD. Same vendor
     * blob path as [LIBHYBRIS], but routed through Mesa+Zink so
     * desktop-GL apps (kitty, alacritty, anything with `#version 140`
     * shaders) work — the [LIBHYBRIS] backend is GLES-only via the
     * `gl-shims/` wrappers, which can't run desktop-GL shaders. Cost:
     * GLES now goes Zink → SPIR-V → Vulkan instead of straight
     * libhybris GLES (single-digit % overhead on most workloads). See
     * [notes/libhybris-zink.md](../../../../../../../notes/libhybris-zink.md).
     */
    LIBHYBRIS_ZINK("libhybris-zink", "libhybris+zink"),

    /**
     * Forward GL/Vulkan command streams to an in-compositor-process
     * gfxstream renderer over a kumquat AF_UNIX socket. No vendor
     * blob inside the chroot — slightly slower per-call, but much
     * more robust to vendor / Android-version drift. When this APK
     * ships the backend, the kumquat server runs as a thread of the
     * compositor app;
     * the chroot-side `libvulkan_gfxstream.so` + ICD JSON ride in
     * the APK and are laid into each rootfs by
     * [me.phie.tawc.install.BridgeInstallProvider] at install time.
     */
    GFXSTREAM("gfxstream", "gfxstream"),

    /**
     * Pure software rendering. No vendor blob, no command-stream
     * forwarding — Mesa's `llvmpipe` (GL/GLES) and `lavapipe` (Vulkan,
     * if the distro ships `vulkan-swrast`) handle every draw on the
     * CPU. Slow and AHB-less (every client falls back to `wl_shm`,
     * which the compositor optionally tints magenta — see
     * [Settings.tintBuffersByType]), but useful when the GPU
     * paths are broken or unavailable. No libhybris or gfxstream env
     * is set; the distro's own Mesa picks llvmpipe via
     * `LIBGL_ALWAYS_SOFTWARE=1` + `GALLIUM_DRIVER=llvmpipe`.
     */
    CPU("cpu", "CPU");

    companion object {
        /**
         * Default backend picked when nothing is saved yet.
         *
         * On x86_64 (emulator) libhybris can't load against bionic
         * (notes/emulator.md "libhybris on x86_64"), so libhybris would
         * just no-op and every GPU client would fall back to SHM. The
         * gfxstream bridge is the only working GPU path there — make
         * it the default when this APK ships it. If gfxstream is
         * disabled at build time, x86_64 falls back to CPU when present.
         * Everywhere else (aarch64 physical), libhybris stays the
         * default — proven, lower latency, no IPC.
         */
        val DEFAULT: GraphicsBackend
            get() {
                val preferred = when (Build.SUPPORTED_ABIS.firstOrNull()) {
                    "x86_64" -> GFXSTREAM
                    else -> LIBHYBRIS
                }
                if (me.phie.tawc.install.EnabledGraphicsBackends.isEnabled(preferred)) {
                    return preferred
                }
                if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                    me.phie.tawc.install.EnabledGraphicsBackends.isEnabled(CPU)) {
                    return CPU
                }
                return me.phie.tawc.install.EnabledGraphicsBackends.enabled.first()
            }

        /**
         * The enabled backend with [key], or null for no key, an
         * unknown one, or one this APK doesn't ship. For per-entry
         * overrides, where null means "use the global setting" —
         * [fromKeyOrDefault] would turn that into a hard pin.
         */
        fun fromKeyOrNull(key: String?): GraphicsBackend? =
            entries.firstOrNull { it.key == key }
                ?.takeIf { me.phie.tawc.install.EnabledGraphicsBackends.isEnabled(it) }

        fun fromKeyOrDefault(key: String?): GraphicsBackend {
            val match = entries.firstOrNull { it.key == key } ?: return DEFAULT
            // Defensive: an APK that turns off a backend (via -PtawcGraphics
            // or a downgrade) shouldn't keep returning the disabled enum
            // for its persisted prefs. Fall back to the build default —
            // which is itself guaranteed-enabled (validated at build time
            // in `app/build.gradle.kts`).
            return if (me.phie.tawc.install.EnabledGraphicsBackends.isEnabled(match)) match else DEFAULT
        }
    }
}
