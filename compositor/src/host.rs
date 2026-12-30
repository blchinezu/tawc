//! Per-Activity output host. Each `OutputHost` represents one Android
//! Activity's `SurfaceView` that the compositor renders into. For now there
//! is at most one host at a time (single-window mode); the multi-window
//! phases populate `TawcState::hosts` with more entries.
//!
//! See `notes/multi-activity.md` for the full design.

use std::ffi::c_void;
use std::sync::{Mutex, OnceLock, mpsc};

use log::info;
use smithay::backend::egl::EGLSurface;
use smithay::reexports::calloop::channel::{Channel, Sender, channel};
use smithay::utils::{Physical, Size};

use crate::scale::{OutputScale, WindowScale};
use crate::window_fit::Area;

/// Activity identifier — stable per Android task. UUID once we get to
/// per-document Activities; for now a hardcoded `"primary"` for the single
/// `CompositorActivity`. The string travels Rust→Kotlin in
/// `spawnActivity`/`finishActivity` reverse-JNI calls and Kotlin→Rust in
/// every per-activity surface/input JNI call.
pub type ActivityId = String;

/// What is on a host's screen, and what its last frames changed there.
pub struct LastFrame {
    pub damage: smithay::backend::renderer::damage::OutputDamageTracker,
    pub history: crate::partial_draw::History,
}

/// State owned by one Android Activity's `SurfaceView`.
///
/// Created when the Activity registers its `Surface`
/// (`nativeRegisterActivitySurface`); the `EGLSurface` is bound to
/// `native_window`. Dropped on surface destroy / Activity destroy. The
/// `ANativeWindow` reference is owned and released in `Drop`.
pub struct OutputHost {
    pub activity_id: ActivityId,

    /// Whether 60 Hz is enough for this window.
    pub speed: crate::display_speed::Speed,
    pub tempo: crate::pacing::Tempo,
    /// A film's pictures are shown on it, or were with the last swap.
    pub beat: Option<crate::pacing::Beat>,

    /// Owned ANativeWindow pointer. Released by `Drop`.
    /// `None` after the Surface has been destroyed but the host record
    /// is still alive (e.g. Activity backgrounded but not yet destroyed).
    native_window: *mut c_void,

    /// EGLSurface bound to `native_window`. `None` while waiting for
    /// the Surface to arrive (Activity spawned but `surfaceCreated`
    /// hasn't fired yet) or after `surfaceDestroyed`.
    pub egl_surface: Option<EGLSurface>,

    /// Physical dimensions of the SurfaceView in pixels.
    pub physical_size: Size<i32, Physical>,

    /// Logical dimensions sent to clients in `xdg_toplevel.configure`
    /// (= physical_size / scale, rounded to logical pixels).
    pub logical_size: (i32, i32),
    /// How much higher `physical_size` would be without the on-screen
    /// keyboard.
    keyboard: i32,
    /// How far windows that the keyboard leaves too little room are moved
    /// up, in logical pixels (`window_fit::pan`).
    pub pan: f64,
    window_scale: WindowScale,
    /// Surface pixels per logical pixel: for everything drawn.
    pub scale: OutputScale,
    /// Screen pixels per logical pixel: for input and the pointer icon.
    pub screen_scale: OutputScale,

    /// True iff this Activity's window has Android focus: mirrored into
    /// `Activated` on assigned toplevels. Updated on
    /// `SurfaceEvent::FocusChanged`, which arrives within ms of
    /// `Register`. Whether the host renders is a separate question
    /// (`DesktopRegistry::host_shown`).
    pub foreground: bool,

    /// Whether this Android Activity is in immersive fullscreen. This is
    /// mirrored into xdg_toplevel state: false means Maximized, true means
    /// Fullscreen.
    pub fullscreen: bool,

    /// What the last drawn frame showed, to skip a tick that would draw
    /// the same picture again (`render::render_frame`). `None` forces the
    /// next draw: the Android surface is new or resized and holds nothing.
    pub last_frame: Option<LastFrame>,

    /// The dimming under a dialog, always the same element to `last_frame`.
    pub scrim_id: smithay::backend::renderer::element::Id,
}

// SAFETY: `native_window` is a raw `ANativeWindow*` (refcount is
// thread-safe per the NDK contract). `EGLSurface` and `EGLContext` are
// !Send by default but only ever touched from the compositor thread —
// calloop requires `TawcState: Send` even though it never moves data
// across threads. Mirrors `RenderState`'s `Send` impl.
unsafe impl Send for OutputHost {}

impl OutputHost {
    /// Take ownership of an `ANativeWindow` reference (caller must have
    /// done `ANativeWindow_acquire`-equivalent — `ANativeWindow_fromSurface`
    /// returns a +1 ref).
    pub fn new(
        activity_id: ActivityId,
        native_window: *mut c_void,
        size: (i32, i32),
        keyboard: i32,
        window_scale: WindowScale,
        app_wide: OutputScale,
    ) -> Self {
        let scale = window_scale.surface(app_wide);
        Self {
            activity_id,
            speed: Default::default(),
            beat: None,
            tempo: Default::default(),
            native_window,
            egl_surface: None,
            physical_size: Size::from(size),
            logical_size: scale.logical_size(size.0, size.1),
            keyboard,
            pan: 0.0,
            window_scale,
            scale,
            screen_scale: window_scale.screen(app_wide),
            foreground: false,
            fullscreen: false,
            last_frame: None,
            scrim_id: smithay::backend::renderer::element::Id::new(),
        }
    }

    pub fn native_window(&self) -> *mut c_void {
        self.native_window
    }

    /// Android is showing this Activity's window: a SurfaceView's Surface
    /// exists only while its window is visible.
    pub fn has_surface(&self) -> bool {
        !self.native_window.is_null()
    }

    /// Replace the Surface (e.g. after `surfaceDestroyed` →
    /// `surfaceCreated` round-trip). Drops the old EGLSurface and
    /// releases the old ANativeWindow before taking the new one.
    /// [`Self::update_size`] goes with it.
    pub fn replace_native_window(&mut self, native_window: *mut c_void) {
        self.egl_surface = None;
        self.last_frame = None;
        if !self.native_window.is_null() {
            unsafe { ndk_sys::ANativeWindow_release(self.native_window as *mut _) };
        }
        self.native_window = native_window;
    }

    /// Forget the Surface (Activity backgrounded / surface destroyed).
    /// Keeps the host record alive so the Activity coming back can
    /// rebind without losing its assigned toplevels.
    pub fn drop_surface(&mut self) {
        self.egl_surface = None;
        self.last_frame = None;
        if !self.native_window.is_null() {
            unsafe { ndk_sys::ANativeWindow_release(self.native_window as *mut _) };
            self.native_window = std::ptr::null_mut();
        }
    }

    pub fn update_size(
        &mut self,
        size: (i32, i32),
        keyboard: i32,
        window_scale: WindowScale,
        app_wide: OutputScale,
    ) {
        self.physical_size = Size::from(size);
        self.keyboard = keyboard;
        self.window_scale = window_scale;
        self.update_scale(app_wide);
    }

    /// What its windows fill.
    pub fn area(&self) -> Area {
        let (w, h) = self.logical_size;
        let full = self.scale.logical_size(self.physical_size.w, self.physical_size.h + self.keyboard);
        Area { w, h, full_h: full.1.max(h) }
    }

    pub fn update_scale(&mut self, app_wide: OutputScale) {
        self.last_frame = None;
        self.scale = self.window_scale.surface(app_wide);
        self.screen_scale = self.window_scale.screen(app_wide);
        self.logical_size = self.scale.logical_size(self.physical_size.w, self.physical_size.h);
    }
}

impl Drop for OutputHost {
    fn drop(&mut self) {
        // Drop EGLSurface first (eglDestroySurface) so the underlying
        // ANativeWindow refcount is back to 1 before we release.
        self.egl_surface = None;
        self.last_frame = None;
        if !self.native_window.is_null() {
            unsafe { ndk_sys::ANativeWindow_release(self.native_window as *mut _) };
            self.native_window = std::ptr::null_mut();
        }
        info!("OutputHost dropped: {}", self.activity_id);
    }
}

// ---------------------------------------------------------------------------
// Surface event channel (Android JNI → compositor thread)
// ---------------------------------------------------------------------------

/// Lifecycle events sent from the JNI thread to the compositor thread.
/// All Activity-side surface management goes through this channel so the
/// compositor thread is the only owner of `OutputHost` records.
pub enum SurfaceEvent {
    /// `surfaceCreated` (or `surfaceChanged` when a host already exists with
    /// no surface). Carries an owned `ANativeWindow*` (refcount +1 from
    /// `ANativeWindow_fromSurface`); the compositor takes ownership.
    Register {
        activity_id: ActivityId,
        native_window: usize,    // *mut c_void as usize for Send-safety
        width: i32,
        height: i32,
        /// What the on-screen keyboard takes from the height.
        keyboard: i32,
        window_scale: WindowScale,
    },
    /// `surfaceChanged` for an already-bound host: dimensions changed.
    /// `EGLSurface` does not need to be recreated — `eglSwapBuffers` picks up
    /// new geometry from `ANativeWindow_setBuffersGeometry` automatically.
    SurfaceChanged {
        activity_id: ActivityId,
        width: i32,
        height: i32,
        /// What the on-screen keyboard takes from the height.
        keyboard: i32,
        window_scale: WindowScale,
    },
    /// `surfaceDestroyed`. Drop the EGLSurface and ANativeWindow but keep
    /// the host record alive (Activity still exists, may rebind). `done`
    /// is answered once nothing can render to the Surface any more: an
    /// unfocused host renders until then, and Android frees the Surface
    /// when the callback returns.
    SurfaceDestroyed { activity_id: ActivityId, done: mpsc::Sender<()> },
    /// Activity `onDestroy`. Remove the host record and ask its windows to
    /// close. One that refuses stays assigned to the host, which is then in
    /// `TawcState::gone_hosts`; Kotlin's `SwipedWindows` deals with it.
    ActivityDestroyed { activity_id: ActivityId },
    /// The process of each window assigned to the host (0: unknown).
    WindowPids { activity_id: ActivityId, response: mpsc::Sender<Vec<i32>> },
    /// Frames the host's windows may draw per 1000 seconds, 0 for no limit.
    MaxFrameRate { activity_id: ActivityId, mhz: i32 },
    /// What touch does in this host's window; `None`: the global setting.
    WindowPointerEmulation { activity_id: ActivityId, mode: Option<crate::pointer_emulation::Mode> },
    /// Android's side puts the host's window into fullscreen or out of it,
    /// also before the host is registered.
    SetFullscreen { activity_id: ActivityId, fullscreen: bool },
    /// The rates in mHz the host's display can take.
    DisplayRates { activity_id: ActivityId, rates: Vec<i32> },
    /// Ask the host's windows to close, keeping the host.
    CloseWindows { activity_id: ActivityId },
    /// `onWindowFocusChanged`. The Activity's window has gained or lost
    /// the system focus. The compositor uses this to track which host is
    /// the foreground host for input routing (touch fallback, keyboard
    /// focus). Phase 7 extends this to drive `Activated`/`Suspended`
    /// configures.
    FocusChanged { activity_id: ActivityId, has_focus: bool },
    /// Runtime output scale change from Settings / test broker.
    OutputScaleChanged { scale: f64 },
    /// Refresh rate (mHz) the Activity's display runs at for this app.
    /// Input that doesn't come through the compositor: a gamepad.
    OtherInput,
    /// `for_now`: only until the window needs the full rate again.
    OutputRefreshChanged { mhz: u32, panel_mhz: i32, for_now: bool },
    /// Runtime toggle for the compositor-owned Xwayland process.
    XwaylandChanged { enabled: bool },
    /// Global pointer emulation setting changed.
    PointerEmulationChanged { mode: crate::pointer_emulation::Mode },
    /// Android gained or lost every mouse-class `InputDevice`. One of the
    /// two reasons the seat advertises `wl_pointer`; ordered with
    /// `FocusChanged` on purpose, like hardware keys.
    MouseAttachedChanged { attached: bool },
    /// Android granted or ended this Activity's pointer capture.
    PointerCaptureChanged { activity_id: ActivityId, captured: bool, time: u32 },
    /// Android Back was pressed while this host's Activity was active.
    BackPressed { activity_id: ActivityId },
    /// Hardware key event from this host's Activity. The keycode is already
    /// translated to Linux evdev form by the JNI entry point.
    HardwareKey {
        activity_id: ActivityId,
        evdev_keycode: u32,
        pressed: bool,
        repeat_count: u32,
    },
    /// A key that another program types into this host's window (typed_key.rs).
    TypeKey {
        activity_id: ActivityId,
        key: crate::typed_key::TypedKey,
        pressed: bool,
        response: mpsc::Sender<crate::typed_key::Typed>,
    },
    /// Reserve a host for a launcher tap; answers the activation token.
    ReserveLaunch {
        launch_id: ActivityId,
        desktop_id: String,
        pointer_emulation: Option<crate::pointer_emulation::Mode>,
        site: bool,
        /// The window starts fullscreen (the entry's "Like F11").
        fullscreen: bool,
        window_scale: WindowScale,
        response: mpsc::Sender<String>,
    },
    /// The launched program's session id is known, or it exited.
    UpdateLaunch { launch_id: ActivityId, sid: Option<i32>, exited: bool },
    /// The launch's splash Activity is gone; `swiped`: the user swiped it
    /// away, so the window it waited for is closed when it comes.
    ReleaseLaunch { launch_id: ActivityId, swiped: bool },
    /// A Linux notification from process `pid` was tapped: answer an
    /// activation token for the app.
    NotificationToken { pid: i32, response: mpsc::Sender<String> },
    /// The tap's grace period is over: front the sender's window unless
    /// the token was used.
    NotificationFallback { token: String },
    /// Share a window, or the Android screen, with a Linux app
    /// (screenshare.rs): answer the stream's size, or `None` if it can't be
    /// shared.
    ShareStart {
        token: u32,
        source: crate::screenshare::Source,
        response: mpsc::Sender<Option<(i32, i32)>>,
    },
    /// A picture of the Android screen for such a share.
    ShareFrame { token: u32, picture: crate::screenshare::ScreenPicture },
    /// A connection to the PipeWire of the share's distro.
    ShareRemote { token: u32, response: mpsc::Sender<Option<std::os::fd::OwnedFd>> },
    /// End that share.
    ShareStop { token: u32 },
    /// Test hook: ask every attached client window to close.
    CloseAllClientsForTest { response: mpsc::Sender<usize> },
}

// SAFETY: `native_window` is stored as `usize` to keep `SurfaceEvent: Send`;
// `ANativeWindow` itself is reference-counted and the refcount ops are
// thread-safe per the NDK contract.

static SURFACE_EVENT_SENDER: OnceLock<Mutex<Option<Sender<SurfaceEvent>>>> = OnceLock::new();

/// Replace the sender used by `send_surface_event`. Called once per
/// compositor startup from `event_loop::run`.
pub fn set_surface_event_sender(sender: Sender<SurfaceEvent>) {
    let cell = SURFACE_EVENT_SENDER.get_or_init(|| Mutex::new(None));
    *cell.lock().unwrap() = Some(sender);
}

/// Drop the sender. Called when the event loop exits.
pub fn clear_surface_event_sender() {
    if let Some(cell) = SURFACE_EVENT_SENDER.get() {
        *cell.lock().unwrap() = None;
    }
}

/// Send a surface event from the JNI thread. Returns false if no compositor
/// is currently running (e.g. between `nativeStopCompositor` and
/// `nativeStartCompositor`) or the event loop has gone away.
pub fn send_surface_event(event: SurfaceEvent) -> bool {
    if let Some(cell) = SURFACE_EVENT_SENDER.get() {
        if let Some(sender) = cell.lock().unwrap().as_ref() {
            return sender.send(event).is_ok();
        }
    }
    false
}

/// Build a fresh `(Sender, Channel)` for surface events. The sender is
/// installed via `set_surface_event_sender`; the channel is plugged into
/// the calloop loop.
pub fn create_surface_event_channel() -> Channel<SurfaceEvent> {
    let (sender, channel) = channel();
    set_surface_event_sender(sender);
    channel
}

/// Generate a fresh ActivityId for a new host. Phase 5+ uses this to mint
/// a UUID that travels through `spawnActivity` → Intent.data →
/// `nativeRegisterActivitySurface`. We avoid pulling in the `uuid` crate;
/// the value just needs to be globally unique within a compositor run.
pub fn new_activity_id() -> ActivityId {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    // Mix in epoch nanos so ids stay unique across compositor restarts
    // (Activities surviving in the recents list from a previous run
    // would otherwise collide with new ids).
    let epoch_nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    format!("a-{:x}-{:x}", epoch_nanos, n)
}
