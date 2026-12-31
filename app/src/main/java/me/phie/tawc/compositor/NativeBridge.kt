package me.phie.tawc.compositor

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PointerIcon
import android.view.Surface
import android.view.inputmethod.EditorInfo
import androidx.core.net.toUri
import kotlinx.coroutines.flow.StateFlow
import me.phie.tawc.Screens
import me.phie.tawc.launcher.LaunchEvent
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.Typing
import me.phie.tawc.terminal.TerminalPane
import java.lang.ref.WeakReference

object NativeBridge {
    private const val TAG = "tawc"
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Sticky keyboard visibility by Activity. A show can arrive before the
     *  corresponding CompositorActivity has registered with the Service; the
     *  Service replays only that Activity's pending show on registration. */
    /** Activities whose focused text field wants the keyboard, and how ([KeyboardGate]). */
    private val pendingKeyboardByActivity = mutableMapOf<String, Int>()

    /** The currently active TawcInputConnection. Set by TawcInputConnection's
     *  init, cleared by closeConnection. The Wayland-to-Android Editable sync
     *  pushes through this; the dev IC actions (`ic-commit-text`, …) also
     *  reuse it so multi-step IME flows (compose → finish → commit) share
     *  Editable state. */
    private var activeICRef: WeakReference<TawcInputConnection>? = null

    var activeInputConnection: TawcInputConnection?
        get() = activeICRef?.get()
        set(value) { activeICRef = value?.let { WeakReference(it) } }

    /** Outbound calls to the system IME (showSoftInput, updateSelection,
     *  …) go through this. Default is the production [RealImeOutput];
     *  the dev `test-init` broker action swaps in a `RecordingImeOutput`
     *  so input integration tests don't race the system IME's reaction
     *  to `updateSelection`. See [ImeOutput] kdoc. */
    @Volatile var imeOutput: ImeOutput = RealImeOutput

    /** `(EditorInfo.inputType, extraImeOptionsFlags)` by Activity for the focused
     *  Wayland text-input field. Driven by the Wayland client via
     *  text-input-v3's `set_content_type`, pushed up by
     *  [onContentTypeChanged], read by `onCreateInputConnection` on the
     *  next IC build. Guarded by a small lock because reverse-JNI writes and
     *  Activity-side IC creation can happen on different threads. */
    private val imeEditorInfoByActivity = mutableMapOf<String, Pair<Int, Int>>()

    /** Activities whose keyboard the keyboard button raised with no text
     *  field to take it: typed text goes out as key presses ([KeyPresses]).
     *  Ends when the keyboard goes down or a field takes over. */
    private val keyModeActivities = mutableSetOf<String>()

    /** The compositor's view of who wants the keyboard button
     *  ([onKeyboardButton]), kept for Activities that register later. */
    private val keyboardButtonByActivity = mutableMapOf<String, Boolean>()

    /** Application context, captured by CompositorService.onCreate so the
     *  reverse-JNI `spawnActivity` callback can `startActivity(...)` even
     *  when no Activity is currently in the foreground. */
    private var appContext: Context? = null

    /** Weak ref to the running CompositorService for finishActivity lookups. */
    private var serviceRef: WeakReference<CompositorService>? = null
    private val fullscreenByActivity = mutableMapOf<String, Boolean>()
    private val pendingFinishActivities = mutableSetOf<String>()

    /** Process start ([CompositorService.ensureActivation]): reverse-JNI
     *  needs a context before any service exists. */
    fun attachContext(context: Context) {
        appContext = context.applicationContext
    }

    fun attachService(service: CompositorService) {
        appContext = service.applicationContext
        serviceRef = WeakReference(service)
        ClipboardBridge.attach(service.applicationContext)
    }

    fun detachService() {
        ClipboardBridge.detach()
        serviceRef = null
        synchronized(pendingKeyboardByActivity) {
            pendingKeyboardByActivity.clear()
        }
        synchronized(imeEditorInfoByActivity) {
            imeEditorInfoByActivity.clear()
            keyModeActivities.clear()
        }
        synchronized(keyboardButtonByActivity) {
            keyboardButtonByActivity.clear()
        }
    }

    /**
     * Look up the live [CompositorService], if any. Public-but-internal
     * for the dev broker action handlers (see `me.phie.tawc.dev.InputActions`,
     * debug builds only) — no production code should reach
     * for this; use [attachService]/[detachService] instead.
     */
    fun serviceRefForDev(): CompositorService? = serviceRef?.get()

    fun consumePendingFinishActivity(activityId: String): Boolean =
        synchronized(pendingFinishActivities) {
            pendingFinishActivities.remove(activityId)
        }

    fun imeEditorInfoForActivity(activityId: String): Pair<Int, Int> =
        synchronized(imeEditorInfoByActivity) {
            if (activityId in keyModeActivities) {
                // Key presses: no suggestions, a letter as it's typed, nothing
                // learned (it may be a password).
                (EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                    EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS) to EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            } else {
                imeEditorInfoByActivity[activityId] ?: (EditorInfo.TYPE_CLASS_TEXT to 0)
            }
        }

    /** A text field of [activityId]'s window takes the keyboard's text. */
    fun textFieldActive(activityId: String): Boolean =
        synchronized(pendingKeyboardByActivity) { activityId in pendingKeyboardByActivity }

    fun inKeyMode(activityId: String): Boolean =
        synchronized(imeEditorInfoByActivity) { activityId in keyModeActivities }

    fun setKeyMode(activityId: String, on: Boolean) {
        synchronized(imeEditorInfoByActivity) {
            if (on) keyModeActivities += activityId else keyModeActivities -= activityId
        }
    }

    /** Whether the compositor wants the keyboard button over [activityId]. */
    fun keyboardButtonWanted(activityId: String): Boolean =
        synchronized(keyboardButtonByActivity) { keyboardButtonByActivity[activityId] == true }

    fun replayPendingKeyboardForActivity(activityId: String, activity: CompositorActivity) {
        val raise = synchronized(pendingKeyboardByActivity) { pendingKeyboardByActivity[activityId] }
        if (raise != null) {
            activity.showKeyboardFromCompositor(raise)
        }
    }

    fun clearActivityImeState(activityId: String) {
        synchronized(pendingKeyboardByActivity) {
            pendingKeyboardByActivity.remove(activityId)
        }
        synchronized(imeEditorInfoByActivity) {
            imeEditorInfoByActivity.remove(activityId)
            keyModeActivities -= activityId
        }
        synchronized(keyboardButtonByActivity) {
            keyboardButtonByActivity.remove(activityId)
        }
    }

    init {
        System.loadLibrary("compositor")
    }

    // --- Compositor lifecycle: called from CompositorService ---

    /** Start the Rust compositor thread. Returns true if this call spawned
     *  it, false if one was already running. Waits out a previous run that
     *  is still tearing down.
     *  `displayWidthPx`/`displayHeightPx` are the Android panel metrics; they
     *  seed a provisional `wl_output` mode so clients that connect before any
     *  Activity exists still see a display. The first real output size comes
     *  from [nativeRegisterActivitySurface]. */
    external fun nativeStartCompositor(
        outputScale: Float,
        displayWidthPx: Int,
        displayHeightPx: Int,
        xwayland: Boolean,
        /** [me.phie.tawc.PointerEmulation.ordinal]. */
        pointerEmulation: Int,
    ): Boolean

    /** Stop the Rust compositor thread and wait until it is gone. The
     *  thread then reports through [onCompositorStopped]. */
    external fun nativeStopCompositor()

    /** True while a compositor thread exists, including one tearing down. */
    external fun nativeIsCompositorRunning(): Boolean

    /** Bind the process-lifetime Wayland/X11 sockets and watch them for
     *  the first connection, which calls [onActivationRequested].
     *  Idempotent. Needs the `TAWC_*` env ([me.phie.tawc.AppEnvironment]).
     *  [xwaylandAvailable]: this build and device ship an Xwayland. */
    external fun nativeStartActivation(xwayland: Boolean, xwaylandAvailable: Boolean)

    /** Debug builds (`compositor-hold`): keep a clientless compositor up. */
    external fun nativeSetCompositorHold(hold: Boolean)

    /** Reconcile the per-distro ando broker listeners to exactly the
     *  enabled set (run Android commands from rootfs guests — see
     *  notes/ando.md). `ids[i]` is an install id and `paths[i]` its
     *  host-side socket path; the arrays are parallel. Driven by
     *  [me.phie.tawc.AndoBrokers.refresh] at startup and on every ando
     *  install/uninstall/toggle. Idempotent. */
    external fun nativeSyncAndoBrokers(ids: Array<String>, paths: Array<String>)

    // --- Launch splash (me.phie.tawc.launcher.LaunchRegistry) ---

    /** Reserve the splash Activity [launchId] as the host for the launch's
     *  first window. Returns the activation token to hand the program, or
     *  null if no compositor answered. Blocks until the event loop has it. */
    external fun nativeReserveLaunchHost(
        launchId: String,
        desktopId: String,
        /** The entry's [me.phie.tawc.PointerEmulation.ordinal] override,
         *  or -1 for the global setting. */
        pointerEmulation: Int,
        /** A website: the program is its browser, whose other windows don't take over [pointerEmulation]. */
        site: Boolean,
        /** Start the window fullscreen ([me.phie.tawc.launcher.StartFullscreen.APP]). */
        fullscreen: Boolean,
        /** [me.phie.tawc.battery.WindowScale]. */
        guiScale: Float,
        resolution: Float,
    ): String?

    /** The launched program's session id (0: unknown), or that it exited. */
    external fun nativeUpdateLaunch(launchId: String, sid: Int, exited: Boolean)

    // --- Screen sharing (me.phie.tawc.share.ScreenShares) ---

    /** Share [activityId]'s window as [token]: `tawc-share` connects with
     *  it. An empty id shares the Android screen, in pictures of [width] x
     *  [height]. Returns the stream's size, width in the upper half, or 0. */
    external fun nativeStartShare(token: Int, activityId: String, width: Int, height: Int): Long

    /** The size to share a [width] x [height] screen in, packed the same way. */
    external fun nativeShareSize(width: Int, height: Int): Long

    /** Copy a picture of the Android screen (direct [pixels], RGBA rows
     *  [stride] bytes apart) into share [token]'s stream. False if it
     *  can't take one now. Blocks for the copy. */
    external fun nativeShareFrame(token: Int, pixels: java.nio.ByteBuffer, stride: Int, width: Int, height: Int): Boolean

    /** A connection to the PipeWire of share [token]'s distro: an fd the
     *  caller owns, or -1. Blocks up to 2 s. */
    external fun nativeOpenShareRemote(token: Int): Int

    /** End share [token]; its `tawc-share` then exits. */
    external fun nativeStopShare(token: Int)

    // --- Camera (me.phie.tawc.camera, compositor/src/camera_frame.rs) ---

    /** Convert a camera's planes into [out] as [plan] says ([me.phie.tawc.camera.YuvGather]).
     *  All buffers direct. False if nothing was done. */
    external fun nativeCameraFrame(plan: IntArray, y: java.nio.ByteBuffer, u: java.nio.ByteBuffer, v: java.nio.ByteBuffer, out: java.nio.ByteBuffer): Boolean

    /** Map [size] bytes of a Linux program's frame buffers, a memfd sealed
     *  against shrinking, or null. [fd] stays the caller's. */
    external fun nativeCameraMap(fd: Int, size: Int): java.nio.ByteBuffer?

    /** Undo [nativeCameraMap]; no use of [map] or its slices after this. */
    external fun nativeCameraUnmap(map: java.nio.ByteBuffer)

    // --- Linux notification taps (me.phie.tawc.notify.LinuxNotifications) ---

    /** An activation token for a tap on a notification from process [pid]
     *  (0: unknown), or null if no compositor answered. Blocks up to 1 s. */
    external fun nativeNotificationToken(pid: Int): String?

    /** The tap's grace period is over: front [token]'s sender's newest
     *  window unless the app used the token. */
    external fun nativeNotificationFallback(token: String)

    /** Drop the reservation: the splash is gone. [swiped]: by the user,
     *  so its window is closed when it comes ([onSwipedWindow]). */
    external fun nativeReleaseLaunchHost(launchId: String, swiped: Boolean)

    // --- Per-Activity surface lifecycle: called from CompositorActivity ---

    /** Register an Activity's `SurfaceView.Surface` with the compositor.
     *  The compositor takes ownership of an `ANativeWindow` derived from
     *  the Surface and creates an `EGLSurface` bound to it. */
    external fun nativeRegisterActivitySurface(
        activityId: String,
        surface: Surface,
        width: Int,
        height: Int,
        /** What the on-screen keyboard takes from [height]. */
        keyboard: Int,
        /** The window's own scale, 0 for the app-wide one. */
        guiScale: Float,
        /** Surface pixels per screen pixel. */
        resolution: Float,
    )

    /** Notify the compositor that an Activity's Surface dimensions or scale
     *  changed; see [nativeRegisterActivitySurface]. */
    external fun nativeOnActivitySurfaceChanged(
        activityId: String,
        width: Int,
        height: Int,
        keyboard: Int,
        guiScale: Float,
        resolution: Float,
    )

    /** Notify the compositor that an Activity's Surface was destroyed.
     *  The host record is retained — the Activity may rebind on resume. */
    external fun nativeOnActivitySurfaceDestroyed(activityId: String)

    /** Notify the compositor that an Activity is being destroyed.
     *  In multi-window mode this drops the host and any toplevels assigned
     *  to it. For phase 0/1 (single Activity) it just removes the host. */
    external fun nativeOnActivityDestroyed(activityId: String)

    /** The process of each window assigned to [activityId], also after that
     *  is gone (0: unknown); null without a compositor. Blocking. */
    external fun nativeWindowPids(activityId: String): IntArray?

    /** Forward a touch event from a specific Activity's SurfaceView to
     *  the compositor. The activityId tags the event so the compositor
     *  can route it to the right host's foreground toplevel. [more]: a
     *  move of another finger from the same MotionEvent follows. */
    external fun nativeOnTouchEvent(activityId: String, action: Int, pointerId: Int, x: Float, y: Float, eventTime: Long, more: Boolean)

    /** Forward a real pointer (mouse) event from an Activity's SurfaceView.
     *  Mouse-source MotionEvents never go down [nativeOnTouchEvent]; see
     *  notes/input.md for the source split.
     *
     *  `kind` is 0 = motion, 1 = button, 2 = axis, 3 = cancel (sent before
     *  the releases when Android takes the mouse away). `button` is a single
     *  `MotionEvent.BUTTON_*` bit (mapped to evdev `BTN_*` natively),
     *  `vscroll`/`hscroll` are raw `AXIS_VSCROLL`/`AXIS_HSCROLL` detents
     *  (native applies the Wayland sign and units), `fromTouchpad` picks
     *  `wl_pointer.axis_source`, and `stop` marks the end of a touchpad
     *  scroll gesture. */
    external fun nativeOnPointerEvent(
        activityId: String,
        kind: Int,
        x: Float,
        y: Float,
        button: Int,
        pressed: Boolean,
        vscroll: Float,
        hscroll: Float,
        fromTouchpad: Boolean,
        stop: Boolean,
        eventTime: Long,
    )

    /** Tell the compositor whether any mouse-class InputDevice is attached.
     *  Drives one of the two reasons the seat advertises `wl_pointer`.
     *  Pushed by [MouseWatcher]. */
    external fun nativeOnMouseAttachedChanged(attached: Boolean)

    /** Forward an Activity window-focus change. The compositor uses this
     *  to track `foreground_host`; phase 7 will use the same hook to
     *  send `Activated`/`Suspended` configures and pause frame callbacks. */
    external fun nativeOnActivityFocusChanged(activityId: String, hasFocus: Boolean)

    /** Android granted or ended the Activity's pointer capture. */
    external fun nativeOnPointerCaptureChanged(activityId: String, captured: Boolean, eventTime: Long)

    /** Let the compositor consume Android Back using Wayland window state. */
    external fun nativeOnBackPressed(activityId: String)

    /** Forward a hardware key event from the focused compositor view. Returns
     *  false when the key is intentionally unmapped so Android can continue
     *  normal system handling (Back, volume, media keys, etc.). */
    external fun nativeOnHardwareKeyEvent(
        activityId: String,
        keycode: Int,
        pressed: Boolean,
        repeatCount: Int,
    ): Boolean

    /** One side of a key that another program types into [activityId]'s
     *  window; [symbol]: [key] is a keysym, else a Linux key code. Answers
     *  typed_key.rs's `Typed`, -1 without a compositor. Blocking. */
    external fun nativeTypeKey(activityId: String, key: Int, symbol: Boolean, pressed: Boolean): Int

    /** The character of a keysym, or 0. */
    external fun nativeKeysymChar(keysym: Int): Int

    // --- Text input: Android InputConnection → Compositor ---
    //
    // These are the JNI primitives the production [TawcInputConnection]
    // calls into the Rust compositor with. Tests never call them
    // directly — there is intentionally no broker action that reaches
    // these — because that would bypass the IC's state machine
    // (`computeReplaceDeltas`, the Editable mirror, the
    // `composingRegionIsPreedit` short-circuit) and let wayland-side
    // fallback behaviour hide IC bugs. See `me.phie.tawc.dev.InputActions`.

    /** commitText from InputConnection. `deleteBefore`/`deleteAfter` are
     *  UTF-16 code-unit counts around the cursor that should be removed
     *  from the Wayland client's committed buffer first — non-zero only
     *  when the IME is replacing a region established by
     *  setComposingRegion (still committed text on Wayland), zero
     *  otherwise. The compositor sends this as a single atomic
     *  `delete_surrounding_text` + `commit_string` + `done` so the client
     *  doesn't fire `set_surrounding_text(cause=other)` between the two
     *  and trip our preedit-clearing logic. (Standalone
     *  deleteSurroundingText goes through [nativeSendKeyEvent] from the
     *  IC instead — see TawcInputConnection.)
     *  Production-only — only called from [TawcInputConnection.commitText]. */
    external fun nativeCommitText(text: String, deleteBefore: Int, deleteAfter: Int)

    /** setComposingText from InputConnection. Same delete semantics as
     *  [nativeCommitText]. Production-only — only called from
     *  [TawcInputConnection.setComposingText]. */
    external fun nativeSetComposingText(text: String, deleteBefore: Int, deleteAfter: Int)

    /** finishComposingText from InputConnection. Production-only — only
     *  called from [TawcInputConnection.finishComposingText]. */
    external fun nativeFinishComposingText()

    /** sendKeyEvent mapped to keycode. Production-only — only called
     *  from [TawcInputConnection.sendKeyEvent] (and [TawcInputConnection.deleteSurroundingText],
     *  which translates the delta into Backspace / Forward-Delete key events). */
    external fun nativeSendKeyEvent(keycode: Int)

    /** One half of a real key press/release pair. Used by
     *  [TawcInputConnection.sendKeyEvent] for modified shortcuts where
     *  the modifier has to stay down while the main key is delivered. */
    external fun nativeSendKeyState(keycode: Int, pressed: Boolean)

    /** An IBus client's call ([me.phie.tawc.notify.IbusPortal]); `kind`
     *  and `a`/`b` as in lib.rs `nativeIbusEvent`. Queued with the IME's
     *  own calls on the compositor's text input channel. */
    external fun nativeIbusEvent(kind: Int, bus: Int, ctx: Int, a: Int, b: Int)

    /** Query compositor state on the compositor event loop. */
    external fun nativeQueryState(): String?

    /** Toggle the renderer's per-buffer-type tint (today: magenta SHM
     *  wash). Read live by every frame, so the change is visible on the
     *  next paint. */
    external fun nativeSetTintBuffersByType(enabled: Boolean)

    /** Make every frame wait for its GPU work after the swap, so a
     *  `wl_buffer.release` can't race the GPU's reads. Off by default;
     *  [me.phie.tawc.launcher.EntryLauncher] turns it on for good at the
     *  first Zink GPU launch (notes/libhybris-zink.md). */
    external fun nativeSetWaitFrameFence(enabled: Boolean)

    /** Update the compositor output scale live. The compositor propagates
     *  this through wl_output, fractional-scale, and xdg configure events. */
    external fun nativeSetOutputScale(scale: Float)

    /** Input that goes past the compositor: the display has to be fast. */
    external fun nativeOtherInput()

    /** Display refresh rate (mHz) for `wl_output.mode`, or [forNow]: TAWC has
     *  the display run slower, and the programs aren't told. [panelMhz]: what
     *  it runs at itself, 0 if unknown. */
    external fun nativeSetOutputRefreshRate(mhz: Int, panelMhz: Int, forNow: Boolean)

    /** Start/stop the compositor-owned Xwayland server live. */
    external fun nativeSetXwaylandEnabled(enabled: Boolean)

    /** Global pointer emulation: [me.phie.tawc.PointerEmulation.ordinal]. */
    external fun nativeSetPointerEmulation(mode: Int)

    /** The same for the window of [activityId] only; -1: as the app-wide one. */
    external fun nativeSetWindowPointerEmulation(activityId: String, mode: Int)

    /** Put [activityId]'s window into fullscreen or out of it; it comes back
     *  through [setActivityFullscreen]. False if no compositor runs. */
    external fun nativeSetFullscreen(activityId: String, fullscreen: Boolean): Boolean

    /** Test hook: ask every attached Wayland/XWayland client window to close. */
    external fun nativeCloseAllClientsForTest(): Int

    /** Announce that Android's clipboard holds a text clip, without reading
     *  it. [timestampMs] is the ClipDescription timestamp (0 if the OEM
     *  build doesn't stamp clips); [ownWrite] marks TAWC's own
     *  Wayland→Android mirror writes. Content is fetched lazily at paste
     *  time via [fetchClipboardText]. */
    external fun nativeOnAndroidClipAvailable(timestampMs: Long, ownWrite: Boolean)

    /** Structured debug counters for clipboard integration tests. */
    external fun nativeClipboardDebugState(): String?

    /**
     * Scan a rootfs for installed `.desktop` apps, merged with the
     * install's `launcher/entries.json` (overrides + shortcuts). Returns
     * a JSON array string ([me.phie.tawc.launcher.LauncherEntry.parseList]
     * has the shape; sorted by name, de-duplicated by id,
     * NoDisplay/Hidden filtered out). Empty `[]` if
     * the rootfs has no apps or doesn't exist. The work is pure file I/O
     * with no compositor-state interaction, so this is safe to call from
     * any thread ([me.phie.tawc.launcher.AppLists] calls it on Dispatchers.IO).
     */
    external fun nativeLauncherScan(rootfs: String): String

    /** Resolve one `Icon=` value (name or in-rootfs absolute path) the
     *  way the launcher scan does: a decodable PNG path, or empty. File
     *  I/O and maybe an SVG render; call on Dispatchers.IO. */
    external fun nativeResolveIcon(rootfs: String, value: String): String

    /** Every icon name in the rootfs, as a JSON array of
     *  `{name, user}` sorted by name; `user` = has a copy under
     *  `/root/.local/share/icons`. Call on Dispatchers.IO. */
    external fun nativeListIcons(rootfs: String): String

    /** Rasterize the SVG at [src] to a [px]² PNG at [dst] (resvg, the
     *  icon cache's renderer). False on any failure. Call on
     *  Dispatchers.IO. */
    external fun nativeRasterizeIcon(src: String, dst: String, px: Int): Boolean

    // --- Remote access (me.phie.tawc.remote.RemoteSession; notes/remote-access.md) ---

    /** Start the agent from a JSON request; null when started, else why
     *  not (one already runs, bad relay URL, …). */
    external fun nativeRemoteStart(request: String): String?

    /** Stop and join the agent, hanging up every login. Idempotent. */
    external fun nativeRemoteStop()

    /** Agent status JSON; `{"state":"stopped"}` if nothing ever ran. */
    external fun nativeRemoteStatus(): String

    // Embedded ZeroTier node (notes/zerotier.md). Inert until
    // nativeZtStart; [onZtChanged] reports status changes.
    /** Null when running, else why not. */
    external fun nativeZtStart(stateDir: String): String?
    external fun nativeZtStop()
    external fun nativeZtJoin(networkId: String)
    external fun nativeZtLeave(networkId: String)
    /** [fd] is detached from its ParcelFileDescriptor: the node owns it.
     *  Ids are comma-separated; [routeAllIds] those routing all traffic. */
    external fun nativeZtSetTunnel(fd: Int, networkIds: String, routeAllIds: String): Int
    external fun nativeZtClearTunnel()
    /** The phone's traffic takes another network now, or has another address. */
    external fun nativeZtNetworkChanged()
    external fun nativeZtSockets(): IntArray
    external fun nativeZtStatus(): String

    // --- Pausing and slowing down Linux apps (me.phie.tawc.battery.AppPower) ---
    // An app is given by its windows' processes and its sessions.

    /** One app per line, `roots;sids;tty`, for windows' processes. */
    external fun nativeAppGroups(windows: IntArray, services: IntArray): String?
    external fun nativeAppSignal(roots: IntArray, sids: IntArray, what: Int): Int
    external fun nativeAppThrottle(roots: IntArray, sids: IntArray, on: Boolean): Int
    /** Exactly [pids] of the app's pages stand still, whatever the rest of it does. */
    external fun nativePagesHold(roots: IntArray, sids: IntArray, pids: IntArray): Int
    /** Those of [pids] that stand still may run for a moment. */
    external fun nativePagesBreathe(pids: IntArray, run: Boolean)
    /** Bytes [pids] hold, shared memory included: a browser's grow with what its stopped pages haven't read.
     *  Not [closely]: with everybody's shared memory, which is much cheaper to ask for. */
    external fun nativeHeldMemory(pids: IntArray, closely: Boolean): Long
    /** Whether one of [pids] has work to do. Takes 100 ms. */
    external fun nativePagesBusy(pids: IntArray): Boolean
    external fun nativePagesThrottle(roots: IntArray, sids: IntArray, pids: IntArray, on: Boolean): Int
    /** Those of [pids] with a running sound stream. Takes 250 ms if one is open. */
    external fun nativePagesWithSound(pids: IntArray): IntArray?
    /** A download or package lock the app has open, or null. */
    external fun nativeAppBusyFile(roots: IntArray, sids: IntArray): String?
    external fun nativeAppDescribe(roots: IntArray, sids: IntArray): String?
    external fun nativeResumeLeftovers(): Int
    /** Of the terminal behind the pty master [fd]: 1 while it waits for whole lines, 2 while
     *  it shows what is typed; -1 when it is gone. */
    external fun nativeTtyMode(fd: Int): Int
    external fun nativeX11ClipboardOwner(): Int
    external fun nativeCloseWindows(activityId: String)
    /** Frames a window may draw per 1000 seconds, 0 for no limit. */
    external fun nativeSetMaxFrameRate(activityId: String, mhz: Int)
    /** The rates (mHz) the window's display can take. */
    external fun nativeSetDisplayRates(activityId: String, mhz: IntArray)

    // --- Reverse JNI: Compositor → Android (called from compositor thread) ---

    /** Called from native when a Wayland client enables text input, when
     *  [raise] ([KeyboardGate]) changes, and when the client asks. */
    @JvmStatic
    fun onShowKeyboard(activityId: String, raise: Int) {
        // The moments are over by the time an Activity is recreated.
        if (raise < KeyboardGate.ASKED) synchronized(pendingKeyboardByActivity) {
            pendingKeyboardByActivity[activityId] = raise
        }
        // A text field takes the keyboard's text from now on.
        setKeyMode(activityId, false)
        mainHandler.post {
            serviceRef?.get()
                ?.getActivity(activityId)
                ?.showKeyboardFromCompositor(raise)
        }
    }

    /** The compositor's take on the keyboard button over [activityId]
     *  (text_input.rs): wanted where it can't see that window's text
     *  fields, or not all of them. A setting can override it. */
    @JvmStatic
    fun onKeyboardButton(activityId: String, wanted: Boolean) {
        synchronized(keyboardButtonByActivity) { keyboardButtonByActivity[activityId] = wanted }
        mainHandler.post {
            serviceRef?.get()?.getActivity(activityId)?.keyboardButtonWantedChanged()
        }
    }

    /** Text for an IBus client (lib.rs `ibus_signal_from_native`). Only
     *  queues the D-Bus signal: the compositor thread must not wait on a
     *  socket, and the order against later keys is kept by the queue. */
    @JvmStatic
    fun onIbusSignal(kind: Int, bus: Int, ctx: Int, text: String, a: Int, b: Int) {
        me.phie.tawc.notify.IbusPortal.signal(kind, bus, ctx, text, a, b)
    }

    /** Called from native when a Wayland client disables text input. */
    @JvmStatic
    fun onHideKeyboard(activityId: String) {
        synchronized(pendingKeyboardByActivity) {
            pendingKeyboardByActivity.remove(activityId)
        }
        mainHandler.post {
            serviceRef?.get()
                ?.getActivity(activityId)
                ?.hideKeyboardFromCompositor()
        }
    }

    /**
     * Called from native (compositor policy) to spawn a new
     * [CompositorActivity] for a freshly-assigned host. The activityId is
     * encoded into the Intent's data URI so Android's documentLaunchMode
     * treats each id as its own task.
     *
     * Phase 5 wires this up; for phase 0-4 the policy stays in
     * single-Activity mode and never calls it.
     */
    @JvmStatic
    fun spawnActivity(activityId: String) {
        mainHandler.post {
            val ctx = appContext ?: run {
                Log.e(TAG, "spawnActivity($activityId): no appContext yet")
                return@post
            }
            unopened[activityId] = SystemClock.uptimeMillis()
            Screens.start(ctx, CompositorActivity.windowIntent(ctx, activityId))
        }
    }

    /** Windows whose Activity was started and isn't there. Android ignores a
     *  start from the background without a word. Main thread. */
    private val unopened = LinkedHashMap<String, Long>()

    fun activityOpened(activityId: String) {
        unopened.remove(activityId)
    }

    /** TAWC is on screen again: now Android lets those open. Main thread. */
    fun openMissing(context: Context) {
        if (unopened.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        for ((id, at) in unopened.toMap()) {
            if (now - at < MISSING_MS) continue
            Log.i(TAG, "opening the window $id, which came while TAWC was in the background")
            unopened[id] = now
            Screens.start(context, CompositorActivity.windowIntent(context, id))
        }
    }

    /** An Activity that Android starts is there sooner. */
    private const val MISSING_MS = 2_000L

    /** Called from native: a window came whose splash was swiped away. */
    @JvmStatic
    fun onSwipedWindow(launchId: String) {
        appContext?.let { SwipedWindows.came(it, launchId) }
    }

    /** Called from native: a window was assigned to the launch's splash host. */
    @JvmStatic
    fun onLaunchMatched(launchId: String) {
        LaunchRegistry.dispatch(launchId, LaunchEvent.Matched)
    }

    /** Called from native: the launch's window rendered; the splash can go. */
    @JvmStatic
    fun onLaunchShown(launchId: String) {
        LaunchRegistry.dispatch(launchId, LaunchEvent.Shown)
    }

    /** Called from native (xdg-activation): bring an existing window's task
     *  to the front. */
    @JvmStatic
    fun activateActivity(activityId: String) {
        mainHandler.post {
            val ctx = appContext ?: return@post
            if (!me.phie.tawc.battery.AppPower.staysBehind(activityId)) moveActivityToFront(ctx, activityId)
        }
    }

    /** Bring [activityId]'s task to the front where the user is, or [beside]
     *  TAWC's home ([Screens.toFront]). False if it has none. Any thread. */
    fun moveActivityToFront(context: Context, activityId: String, beside: Boolean = false): Boolean =
        Screens.toFront(context, activityId, "tawc://activity/$activityId".toUri(), beside) {
            CompositorActivity.windowIntent(context, activityId)
        }

    /** Open windows, most recently focused first; empty with no compositor. */
    fun openWindows(): List<OpenWindow> = openWindowsFlow()?.value ?: emptyList()

    fun openWindowsFlow(): StateFlow<List<OpenWindow>>? = serviceRef?.get()?.openWindows

    /** The Activity that shows a window, if there is one. Main thread. */
    fun activityOf(activityId: String): CompositorActivity? = serviceRef?.get()?.getActivity(activityId)

    /** Called from native: the program minimized the window the user is in. */
    @JvmStatic
    fun minimizeActivity(activityId: String) {
        mainHandler.post {
            val ctx = appContext ?: return@post
            if (!GlobalShortcuts.minimized(ctx, activityId)) activityOf(activityId)?.moveTaskToBack(true)
        }
    }

    /** Called from native: a window that was listed never gets an Activity. */
    @JvmStatic
    fun forgetWindow(activityId: String) {
        mainHandler.post { serviceRef?.get()?.removeWindow(activityId) }
    }

    /**
     * Called from native to finish (and remove from recents) the
     * [CompositorActivity] for an activityId. No-op if the Activity has
     * already been destroyed.
     */
    @JvmStatic
    fun finishActivity(activityId: String) {
        mainHandler.post {
            unopened.remove(activityId)
            val service = serviceRef?.get()
            if (service == null) {
                synchronized(pendingFinishActivities) {
                    pendingFinishActivities.add(activityId)
                }
                return@post
            }
            val window = openWindows().firstOrNull { it.activityId == activityId }
            service.removeWindow(activityId)
            val activity = service.getActivity(activityId)
            if (activity == null) {
                synchronized(pendingFinishActivities) {
                    pendingFinishActivities.add(activityId)
                }
                return@post
            }
            synchronized(pendingFinishActivities) {
                pendingFinishActivities.remove(activityId)
            }
            activity.finishFromCompositor()
            if (window != null) appContext?.let { Typing.windowGone(it, window) }
        }
    }

    private val halfFrameRate = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun halfFrameRate(activityId: String): Boolean = activityId in halfFrameRate

    /** [activityId]'s app is throttled on screen. Any thread. */
    fun setHalfFrameRate(activityId: String, on: Boolean) {
        val changed = if (on) halfFrameRate.add(activityId) else halfFrameRate.remove(activityId)
        if (changed) mainHandler.post { serviceRef?.get()?.getActivity(activityId)?.frameRateChanged() }
    }

    private val terminals = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isTerminal(activityId: String): Boolean = activityId in terminals

    /** Reverse-JNI: [activityId]'s window is a terminal program's. */
    @JvmStatic
    fun setTerminal(activityId: String) {
        if (terminals.add(activityId)) mainHandler.post { serviceRef?.get()?.getActivity(activityId)?.frameRateChanged() }
    }

    /** Reverse-JNI: the display rate that is enough for [activityId]'s
     *  window, 0 for the fastest. */
    @JvmStatic
    fun setDisplayRate(activityId: String, mhz: Int) {
        mainHandler.post { serviceRef?.get()?.getActivity(activityId)?.setDisplayRate(mhz) }
    }

    /** Reverse-JNI: whether moving pictures are on the screen, a video or a game. */
    @JvmStatic
    fun setMoving(moving: Boolean) {
        me.phie.tawc.audio.AudioBridge.moving = moving
    }

    private val keepScreenOn = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Programs that asked on their session bus, by bus ([me.phie.tawc.notify.ScreenSaver]). */
    private val keepScreenOnPids = java.util.concurrent.ConcurrentHashMap<String, Set<Int>>()

    /** Whether [activityId]'s program wants the screen on: a video plays. */
    fun keepsScreenOn(activityId: String): Boolean {
        if (activityId in keepScreenOn) return true
        val pid = openWindows().firstOrNull { it.activityId == activityId }?.pid ?: 0
        return pid > 0 && keepScreenOnPids.values.any { pid in it }
    }

    /** The programs [pids] of the distro's [bus] want the screen on. Any thread. */
    fun setKeepScreenOnPids(bus: String, pids: Set<Int>) {
        if (pids.isEmpty()) keepScreenOnPids.remove(bus) else keepScreenOnPids[bus] = pids
        mainHandler.post {
            val service = serviceRef?.get() ?: return@post
            for (window in openWindows()) service.getActivity(window.activityId)?.keepScreenOnChanged()
        }
    }

    /** Reverse-JNI: [keepsScreenOn] changed (keep_on.rs). */
    @JvmStatic
    fun setKeepScreenOn(activityId: String, on: Boolean) {
        if (on) keepScreenOn.add(activityId) else keepScreenOn.remove(activityId)
        mainHandler.post { serviceRef?.get()?.getActivity(activityId)?.keepScreenOnChanged() }
    }

    fun fullscreenForActivity(activityId: String): Boolean =
        synchronized(fullscreenByActivity) { fullscreenByActivity[activityId] == true }

    /** A launch's splash task starts fullscreen; the compositor learns it
     *  from [nativeReserveLaunchHost]. */
    fun presetActivityFullscreen(activityId: String, fullscreen: Boolean = true) {
        synchronized(fullscreenByActivity) { fullscreenByActivity[activityId] = fullscreen }
    }

    @JvmStatic
    fun setActivityFullscreen(activityId: String, fullscreen: Boolean) {
        synchronized(fullscreenByActivity) {
            fullscreenByActivity[activityId] = fullscreen
        }
        mainHandler.post {
            val service = serviceRef?.get() ?: return@post
            service.setWindowFullscreen(activityId, fullscreen)
            service.getActivity(activityId)?.setFullscreenFromCompositor(fullscreen)
        }
    }

    /** Called from native when a client locks the pointer, or ends that:
     *  the Activity captures the mouse (pointer_capture.rs). */
    @JvmStatic
    fun setPointerCapture(activityId: String, capture: Boolean) {
        mainHandler.post {
            val activity = serviceRef?.get()?.getActivity(activityId) ?: return@post
            activity.setPointerCaptureFromCompositor(capture)
        }
    }

    /**
     * Called from native when a client sets a named cursor shape
     * (`wp_cursor_shape_v1`, or a `wl_pointer.set_cursor` we could not turn
     * into a bitmap). [shape] is a CSS/cursor-shape-v1 name; the empty string
     * hides the cursor.
     *
     * Android draws the pointer sprite itself when a real mouse is attached,
     * so TAWC maps the request onto the SurfaceView's PointerIcon rather than
     * rendering a second cursor into the Wayland scene. `View.setPointerIcon`
     * must run on the UI thread.
     */
    @JvmStatic
    fun setPointerIcon(activityId: String, shape: String) {
        val type = pointerIconTypeFor(shape)
        mainHandler.post {
            val activity = serviceRef?.get()?.getActivity(activityId) ?: return@post
            activity.setPointerIconFromCompositor(PointerIcon.getSystemIcon(activity, type))
        }
    }

    /**
     * Called from native with a client-drawn cursor image, packed
     * `ARGB_8888` row-major, to be shown at `dstWidth x dstHeight` physical
     * pixels (the surface's logical size times the output scale). The hotspot
     * is in those physical pixels. Used by legacy `wl_pointer.set_cursor`
     * clients — Xwayland is the main one.
     */
    @JvmStatic
    fun setPointerIconBitmap(
        activityId: String,
        pixels: IntArray,
        width: Int,
        height: Int,
        dstWidth: Int,
        dstHeight: Int,
        hotspotX: Int,
        hotspotY: Int,
    ) {
        if (width <= 0 || height <= 0 || dstWidth <= 0 || dstHeight <= 0 ||
            pixels.size < width * height
        ) {
            Log.w(TAG, "setPointerIconBitmap: bad ${width}x$height for ${pixels.size} pixels")
            return
        }
        val source = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        val bitmap = if (dstWidth == width && dstHeight == height) {
            source
        } else {
            // Integer upscales stay crisp; anything else gets filtered.
            val filter = dstWidth % width != 0 || dstHeight % height != 0 ||
                dstWidth < width || dstHeight < height
            Bitmap.createScaledBitmap(source, dstWidth, dstHeight, filter)
        }
        mainHandler.post {
            val activity = serviceRef?.get()?.getActivity(activityId) ?: return@post
            val icon = runCatching {
                PointerIcon.create(bitmap, hotspotX.toFloat(), hotspotY.toFloat())
            }.getOrNull()
            if (icon == null) {
                Log.w(TAG, "setPointerIconBitmap: PointerIcon.create rejected the bitmap")
                return@post
            }
            activity.setPointerIconFromCompositor(icon)
        }
    }

    /**
     * `wp_cursor_shape_v1` / CSS cursor name to the closest Android
     * `PointerIcon` system type. Android has no sprite for several shapes
     * (`cell`, `dnd-*`, the single-direction resizes), so those collapse onto
     * the nearest one that exists.
     */
    private fun pointerIconTypeFor(shape: String): Int = when (shape) {
        "" -> PointerIcon.TYPE_NULL
        "default" -> PointerIcon.TYPE_ARROW
        "context-menu" -> PointerIcon.TYPE_CONTEXT_MENU
        "help" -> PointerIcon.TYPE_HELP
        "pointer" -> PointerIcon.TYPE_HAND
        "progress", "wait" -> PointerIcon.TYPE_WAIT
        "cell" -> PointerIcon.TYPE_CELL
        "crosshair" -> PointerIcon.TYPE_CROSSHAIR
        "text" -> PointerIcon.TYPE_TEXT
        "vertical-text" -> PointerIcon.TYPE_VERTICAL_TEXT
        "alias" -> PointerIcon.TYPE_ALIAS
        "copy" -> PointerIcon.TYPE_COPY
        "move" -> PointerIcon.TYPE_ALL_SCROLL
        "no-drop" -> PointerIcon.TYPE_NO_DROP
        "not-allowed" -> PointerIcon.TYPE_NO_DROP
        "grab" -> PointerIcon.TYPE_GRAB
        "grabbing" -> PointerIcon.TYPE_GRABBING
        "e-resize", "w-resize", "ew-resize", "col-resize" ->
            PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
        "n-resize", "s-resize", "ns-resize", "row-resize" ->
            PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW
        "ne-resize", "sw-resize", "nesw-resize" ->
            PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW
        "nw-resize", "se-resize", "nwse-resize" ->
            PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW
        "all-scroll" -> PointerIcon.TYPE_ALL_SCROLL
        "zoom-in" -> PointerIcon.TYPE_ZOOM_IN
        "zoom-out" -> PointerIcon.TYPE_ZOOM_OUT
        else -> PointerIcon.TYPE_ARROW
    }

    @JvmStatic
    fun updateWindowMetadata(
        activityId: String,
        title: String,
        appId: String,
        desktopId: String,
        desktopName: String,
        iconPath: String,
        installId: String,
        pid: Int,
        x11: Boolean,
    ) {
        mainHandler.post {
            serviceRef?.get()?.updateWindowMetadata(
                activityId = activityId,
                title = title,
                appId = appId,
                desktopId = desktopId,
                desktopName = desktopName,
                iconPath = iconPath,
                installId = installId,
                pid = pid,
                x11 = x11,
            )
        }
    }

    /** Called from native: another program pastes from paused process [pid]. */
    @JvmStatic
    fun onPausedAppNeeded(pid: Int) = me.phie.tawc.battery.AppPower.wake(pid)

    /** Called from the native socket holder: a client is waiting to connect
     *  and no compositor is running. */
    @JvmStatic
    fun onActivationRequested() {
        val ctx = appContext ?: return
        CompositorService.ensureRunning(ctx)
    }

    /** Called from the remote agent's thread for each event. Must not
     *  call the remote natives synchronously ([nativeRemoteStop] joins
     *  that thread). */
    @JvmStatic
    fun onRemoteEvent(json: String) {
        me.phie.tawc.remote.RemoteSession.onNativeEvent(json)
    }

    /** From the ZeroTier thread when the node's status changed. Must not
     *  call [nativeZtStop] synchronously (it joins that thread). */
    @JvmStatic
    fun onZtChanged() {
        me.phie.tawc.zerotier.ZeroTier.onNativeChanged()
    }

    /** Called from the compositor thread as its very last act. */
    @JvmStatic
    fun onCompositorStopped() {
        mainHandler.post {
            serviceRef?.get()?.onCompositorStopped()
        }
    }

    @JvmStatic
    fun onToplevelCountChanged(count: Int) {
        mainHandler.post {
            serviceRef?.get()?.updateToplevelCount(count)
        }
    }

    /**
     * Called from native when the focused Wayland text-input instance's
     * `(content_hint, content_purpose)` resolves to a new Android
     * `(EditorInfo.inputType, imeOptions-flags)`. Caches the values and
     * asks the IME to rebuild its connection so the next
     * `onCreateInputConnection` carries the new EditorInfo (URL bar →
     * URL keyboard, etc.). Compositor dedupes; we don't repeat the dedupe
     * here.
     */
    @JvmStatic
    fun onContentTypeChanged(activityId: String, inputType: Int, imeFlags: Int) {
        synchronized(imeEditorInfoByActivity) {
            imeEditorInfoByActivity[activityId] = inputType to imeFlags
        }
        mainHandler.post {
            serviceRef?.get()
                ?.getActivity(activityId)
                ?.restartInputFromCompositor()
        }
    }

    /**
     * Called from native after the focused Wayland client commits a
     * `set_surrounding_text` with the canonical text and selection. Replaces
     * the TawcInputConnection attached to [activityId], if that Activity still
     * owns the active IC, so Gboard's queries (`getTextBeforeCursor`,
     * `getExtractedText`, etc.) match the editor's actual state.
     *
     * Without this, Gboard's text model drifts whenever the Wayland client
     * changes text outside the IME path (cursor moves on touch, autocomplete,
     * paste, undo) — which makes autocorrect, predictions and word boundaries
     * silently wrong.
     *
     * `selStart`/`selEnd` are UTF-16 code unit offsets within `text`.
     * `authoritative` reports (cause=other, or the enable-cycle report of
     * a freshly enabled field) must be applied even mid-composition;
     * non-authoritative (cause=input_method) reports may be the echo of
     * our own preedit and must not cancel an in-progress composition.
     */
    @JvmStatic
    fun onUpdateEditableText(activityId: String, text: String, selStart: Int, selEnd: Int, authoritative: Boolean) {
        mainHandler.post {
            serviceRef?.get()
                ?.getActivity(activityId)
                ?.updateEditableTextFromCompositor(text, selStart, selEnd, authoritative)
        }
    }

    /** Called from native when a Wayland/X11 client selection should become
     * Android's system clipboard text. */
    @JvmStatic
    fun onSetAndroidClipboardText(text: String) {
        mainHandler.post {
            ClipboardBridge.setTextFromCompositor(text)
        }
    }

    /** Called from native, on the event loop, to gate data-control
     *  clipboard reads (`wl-paste`): the `tty_nr` of the terminal the
     *  user is looking at, 0 for none. */
    @JvmStatic
    fun focusedTerminalTty(): Int = TerminalPane.focusedTty()

    /** Called from a native clipboard-fetch thread when a client pastes the
     *  compositor-owned Android selection. Runs the real clipboard read —
     *  deliberately not posted to the main thread, the fetch thread blocks
     *  on the result. Null when the clip is unreadable (TAWC not focused),
     *  not text, or over the size cap. Never throws: some OEM builds throw
     *  SecurityException instead of returning null for unfocused reads, and
     *  an exception left pending on the fetch thread would kill the process
     *  on detach. */
    @JvmStatic
    fun fetchClipboardText(): String? = try {
        ClipboardBridge.getTextForPaste()
    } catch (e: Exception) {
        Log.w(TAG, "fetchClipboardText: clipboard read failed", e)
        null
    }
}
