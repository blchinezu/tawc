//! Custom zwp_text_input_v3 implementation.
//!
//! Bridges Android's InputConnection API and Wayland's text-input-v3 protocol.
//! Both are built around the same concepts (composing text, committing text,
//! deleting surrounding text, content type hints), but differ in details:
//!
//! - Android uses UTF-16 code units for character counts; Wayland uses UTF-8
//!   byte offsets. The compositor converts between them using the client's
//!   stored surrounding text.
//! - Android batches operations via beginBatchEdit/endBatchEdit; Wayland
//!   batches via done events.
//! - Android's IME queries editor state (getTextBeforeCursor etc.); Wayland
//!   clients push state (set_surrounding_text). The compositor mirrors the
//!   client's surrounding text up to Android's BaseInputConnection Editable
//!   so Gboard's queries return the truth.
//!
//! Bypasses Smithay's built-in TextInputManagerState which assumes a Wayland
//! input-method client. Our IME is Android's Gboard via InputConnection/JNI.

use std::collections::HashMap;
use std::sync::Mutex;

use smithay::reexports::calloop::channel;
use smithay::reexports::wayland_server::backend::ObjectId;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::{
    Client, DataInit, Dispatch, DisplayHandle, GlobalDispatch, New, Resource,
};

use crate::compositor::TawcState;
use crate::host::ActivityId;
use crate::text_wish::{says_nothing, FocusReply, TextWish};
use crate::protocol::text_input::server::{
    zwp_text_input_manager_v3::{self, ZwpTextInputManagerV3},
    zwp_text_input_v3::{self, ZwpTextInputV3},
};

// ---------------------------------------------------------------------------
// Android → Compositor text input events (via calloop channel)
// ---------------------------------------------------------------------------

pub enum TextInputEvent {
    /// Insert finalized text (from commitText or tab key). Replaces any
    /// active preedit on the client side per the protocol's done ordering.
    /// `delete_before`/`delete_after` are non-zero when the IME is replacing
    /// a `setComposingRegion`-marked region (committed text on Wayland);
    /// the protocol's atomic done-ordering combines the delete and commit
    /// in one round-trip, which the client treats as IME-initiated rather
    /// than user-typing — important so the client doesn't fire
    /// `set_surrounding_text(cause=other)` between the delete and commit
    /// and trip our preedit-clearing logic.
    CommitString { text: String, delete_before: u32, delete_after: u32 },
    /// Set preedit/composing text (from setComposingText). Same atomic
    /// delete-then-replace contract as [CommitString].
    SetPreeditString { text: String, delete_before: u32, delete_after: u32 },
    /// Finalize current preedit (from finishComposingText): commit it as
    /// final text and clear the preedit. Without this, finishComposingText
    /// would discard the composing text.
    FinishComposingText,
    /// Send an actual wl_keyboard key event (evdev keycode).
    /// Used for Enter, Backspace, Delete, etc. — keys that should be real
    /// key events rather than text-input-v3 operations. Also covers the
    /// IC's translation of standalone `deleteSurroundingText` into
    /// Backspace presses.
    KeyPress { keycode: u32 },
    /// Send one side of a real wl_keyboard key event. Used when Android
    /// delivers a modified key (e.g. Ctrl+C): the modifier must remain
    /// pressed while the main key's press+release is emitted.
    KeyState { keycode: u32, pressed: bool },
    /// An IBus client's call, from the app's IBus service
    /// ([`IbusEvent`], notes/text-input.md "IBus").
    Ibus(IbusEvent),
}

/// Global sender for text input events from JNI. Replaced on compositor restart.
static TEXT_INPUT_SENDER: Mutex<Option<channel::Sender<TextInputEvent>>> = Mutex::new(None);

/// Create the calloop channel pair. Returns the receiver for the event loop.
pub fn create_text_input_channel() -> channel::Channel<TextInputEvent> {
    let (sender, ch) = channel::channel();
    *TEXT_INPUT_SENDER.lock().unwrap() = Some(sender);
    ch
}

pub fn clear_text_input_sender() {
    *TEXT_INPUT_SENDER.lock().unwrap() = None;
}

/// Send a text input event from JNI. No-op if the channel isn't set up yet.
pub fn send_text_input_event(event: TextInputEvent) {
    if let Some(sender) = TEXT_INPUT_SENDER.lock().unwrap().as_ref() {
        let _ = sender.send(event);
    }
}

// ---------------------------------------------------------------------------
// Compositor → Android (reverse JNI calls)
// ---------------------------------------------------------------------------

/// When the keyboard may come up for an enabled text input
/// (notes/text-input.md, "The keyboard waits for a tap"). The values are
/// `KeyboardGate`'s.
#[derive(Clone, Copy, PartialEq, Eq)]
enum KeyboardRaise {
    /// The user taps or clicks while it is enabled.
    Tap = 0,
    /// The user clicks with a mouse; a touch has to show up as one of the
    /// moments below.
    Click = 1,
    /// Not by a tap: no text field is in sight.
    Never = 2,
    /// One moment: the client asked (`show_input_panel`).
    Asked = 3,
    /// One moment: the caret appeared or moved, in a client that does not
    /// ask. Raises it if a touch just happened.
    Caret = 4,
}

fn show_keyboard(activity_id: &str, raise: KeyboardRaise) {
    crate::show_keyboard_from_native(activity_id, raise as i32);
}

fn hide_keyboard(activity_id: &str) {
    crate::hide_keyboard_from_native(activity_id);
}

/// Push the Wayland client's text + selection up to the Android side so
/// the active TawcInputConnection's Editable matches the editor's truth.
/// `sel_start`/`sel_end` are UTF-16 code-unit offsets within `text`.
///
/// `updateFromCompositor` on the Kotlin side replaces the Editable AND
/// pokes `InputMethodManager.updateSelection`, so this single call
/// covers both jobs — the IME sees the new text via Editable queries
/// and the new selection via IMM in one round-trip.
///
/// `authoritative` tells the Kotlin side this report must be applied
/// even mid-composition: `cause=other` reports (out-of-band editor
/// change) and enable-cycle reports (fresh field; an echo of our own
/// preedit is structurally impossible). Non-authoritative reports may be
/// the client echoing our own preedit — Qt/KTextEditor include it in
/// surrounding text — and must not cancel an in-progress composition.
fn update_editable_text(activity_id: &str, text: &str, sel_start: i32, sel_end: i32, authoritative: bool) {
    crate::update_editable_text(activity_id, text, sel_start, sel_end, authoritative);
}

/// Push a new `EditorInfo.inputType` (and a small set of `imeOptions`
/// flags the compositor wants OR'd in) to Android. The Android side
/// caches the values and calls `InputMethodManager.restartInput` so the
/// next `onCreateInputConnection` builds an `EditorInfo` carrying them.
fn push_input_type_to_android(activity_id: &str, input_type: i32, ime_flags: i32) {
    crate::update_ime_content_type_from_native(activity_id, input_type, ime_flags);
}

// ---------------------------------------------------------------------------
// State types
// ---------------------------------------------------------------------------

/// Marker data stored on the ZwpTextInputV3 wayland-server resource.
pub struct TextInputData;

/// An IBus input context the app serves on a distro's session bus
/// (`IbusPortal.kt`, notes/text-input.md "IBus"): `bus` names that bus,
/// `ctx` the context on it.
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct IbusId {
    pub bus: i32,
    pub ctx: i32,
}

/// An IBus client's call, as the app hands it over. IBus has no commit
/// request: each call takes effect at once.
pub enum IbusEvent {
    Created { id: IbusId, pid: u32 },
    Destroyed { id: IbusId },
    /// The bus closed: all its contexts are gone.
    BusGone { bus: i32 },
    Focus { id: IbusId, focused: bool },
    /// The client dropped its composition (a click, a changed field).
    Reset { id: IbusId },
    Capabilities { id: IbusId, caps: u32 },
    /// GTK's purpose and hint numbers, which IBus uses.
    ContentType { id: IbusId, purpose: u32, hints: u32 },
}

/// `IBUS_CAP_PREEDIT_TEXT`: the client shows the preedit itself.
const IBUS_CAP_PREEDIT_TEXT: u32 = 1 << 0;
/// `IBUS_CAP_FOCUS`.
const IBUS_CAP_FOCUS: u32 = 1 << 3;

/// A text input: a Wayland `zwp_text_input_v3`, or an IBus input context
/// of the process `pid`. Both take the same state and Android side; only
/// what goes back to the client differs.
#[derive(Clone)]
enum Instance {
    Wayland(ZwpTextInputV3),
    Ibus { id: IbusId, pid: u32 },
}

#[derive(Clone, PartialEq, Eq, Hash, Debug)]
pub enum InstanceId {
    Wayland(ObjectId),
    Ibus(IbusId),
}

/// What text-input focus names: a surface, whose client's Wayland text
/// inputs take input, or the IBus contexts of the process `pid` while its
/// `window` has keyboard focus (x11_text_input.rs `target_for`).
#[derive(Clone, PartialEq, Debug)]
pub enum Target {
    Surface(WlSurface),
    Ibus { pid: u32, window: WlSurface },
}

impl Instance {
    fn id(&self) -> InstanceId {
        match self {
            Instance::Wayland(ti) => InstanceId::Wayland(ti.id()),
            Instance::Ibus { id, .. } => InstanceId::Ibus(*id),
        }
    }

    /// The text-input version; IBus says nothing about taps, like version 1.
    fn version(&self) -> u32 {
        match self {
            Instance::Wayland(ti) => ti.version(),
            Instance::Ibus { .. } => 1,
        }
    }

    fn is_alive(&self) -> bool {
        match self {
            Instance::Wayland(ti) => ti.is_alive(),
            Instance::Ibus { .. } => true,
        }
    }

    /// Whether this instance takes input while `target` has text-input focus.
    fn serves(&self, target: &Target) -> bool {
        match (self, target) {
            (Instance::Wayland(ti), Target::Surface(s)) => ti.id().same_client_as(&s.id()),
            (Instance::Ibus { pid, .. }, Target::Ibus { pid: p, .. }) => pid == p,
            _ => false,
        }
    }

    fn enter(&self, target: &Target) {
        if let (Instance::Wayland(ti), Target::Surface(s)) = (self, target) {
            ti.enter(s);
        }
    }

    fn leave(&self, target: &Target) {
        if let (Instance::Wayland(ti), Target::Surface(s)) = (self, target) {
            ti.leave(s);
        }
    }

    /// `cursor_begin`/`cursor_end` are byte offsets in `text`. An IBus
    /// client that doesn't show preedit (`shows`) gets the text when it
    /// is committed.
    fn preedit_string(&self, text: Option<String>, cursor_begin: i32, cursor_end: i32, shows: bool) {
        match self {
            Instance::Wayland(ti) => ti.preedit_string(text, cursor_begin, cursor_end),
            Instance::Ibus { id, .. } => {
                if shows {
                    let text = text.unwrap_or_default();
                    let cursor = text
                        .get(..cursor_begin.max(0) as usize)
                        .map_or(0, |t| t.chars().count()) as i32;
                    crate::ibus_signal_from_native(IBUS_PREEDIT, *id, &text, cursor, !text.is_empty() as i32);
                }
            }
        }
    }

    fn commit_string(&self, text: Option<String>) {
        match self {
            Instance::Wayland(ti) => ti.commit_string(text),
            Instance::Ibus { id, .. } => {
                if let Some(text) = text.filter(|t| !t.is_empty()) {
                    crate::ibus_signal_from_native(IBUS_COMMIT, *id, &text, 0, 0);
                }
            }
        }
    }

    /// `before`/`after` are bytes; IBus contexts report no surrounding
    /// text, so they only come from an IME replacing text it typed: ASCII
    /// counts, which are characters too.
    fn delete_surrounding_text(&self, before: u32, after: u32) {
        match self {
            Instance::Wayland(ti) => ti.delete_surrounding_text(before, after),
            Instance::Ibus { id, .. } => {
                crate::ibus_signal_from_native(IBUS_DELETE, *id, "", -(before as i32), (before + after) as i32);
            }
        }
    }

    fn done(&self, serial: u32) {
        if let Instance::Wayland(ti) = self {
            ti.done(serial);
        }
    }
}

/// Kinds of [`crate::ibus_signal_from_native`] (`NativeBridge.onIbusSignal`).
const IBUS_COMMIT: i32 = 0;
const IBUS_PREEDIT: i32 = 1;
const IBUS_DELETE: i32 = 2;

/// Surrounding text reported by a Wayland client via set_surrounding_text.
/// All offsets are UTF-8 byte positions within `text`.
///
/// Caveat: the protocol says surrounding text excludes preedit, but
/// Qt/KTextEditor clients include the active preedit (with the cursor
/// after it) because they render preedit inside the document buffer. So
/// while a preedit is outstanding, `text` may contain it. The one
/// current consumer, `utf16_units_to_bytes` on the combined-delete path,
/// only runs when no outbound preedit is active (the IC rejects
/// delta-bearing edits until cursors resync); any new consumer must
/// consider preedit pollution.
#[derive(Clone)]
struct SurroundingText {
    text: String,
    cursor: usize,
    anchor: usize,
}

/// Why the surrounding text changed, per the protocol's change_cause enum.
#[derive(Clone, Copy, PartialEq, Default)]
enum ChangeCause {
    /// The input method (compositor/IME) caused the change.
    #[default]
    InputMethod,
    /// Something else (user click, arrow keys, etc.) caused the change.
    Other,
}

/// `set_cursor_rectangle`: x, y, width, height.
type CaretRect = (i32, i32, i32, i32);

/// Per-instance state for a zwp_text_input_v3 object.
/// State is double-buffered: pending fields are applied atomically on commit.
#[derive(Default)]
struct InstanceState {
    commit_count: u32,

    // Pending state (applied on next commit)
    pending_enable: bool,
    pending_disable: bool,
    pending_surrounding: Option<SurroundingText>,
    pending_change_cause: ChangeCause,
    pending_content_hint: u32,
    pending_content_purpose: u32,
    pending_caret: Option<CaretRect>,
    pending_described: bool,
    /// The content type said nothing.
    pending_plain: bool,

    // Current (committed) state
    enabled: bool,
    /// The client reported a caret rectangle that is not empty.
    caret: bool,
    /// The client said something about a text field since it enabled (text,
    /// content type or caret), or [`TextWish`] says that it wants text. Qt
    /// enables for every focused window and describes only a real field.
    described: bool,
    /// The last one, kept across enable: GTK repeats the place of a field
    /// that is gone, so only a new place says that a field is there.
    last_caret: Option<CaretRect>,
    /// The client asks for the keyboard itself (it sent `show_input_panel`
    /// before), so a touch that comes without asking missed its fields.
    asks: bool,
    wish: TextWish,
    /// What to tell Android once about this instance: asked, or caret moved.
    moment: Option<KeyboardRaise>,
    surrounding: Option<SurroundingText>,
    /// Most recently committed (hint, purpose). Defaults are (0, normal).
    /// Reset on enable per the protocol.
    content_hint: u32,
    content_purpose: u32,

    /// Last preedit text we sent to this client. Needed so finishComposingText
    /// can commit the composing text rather than discarding it.
    current_preedit: Option<String>,

    /// An IBus context's capabilities (`SetCapabilities`); None for a
    /// Wayland text input.
    ibus_caps: Option<u32>,
    /// An IBus context's content type as text-input v3 (hint, purpose):
    /// set once by the client, applied on every commit.
    ibus_content: (u32, u32),
}

impl InstanceState {
    /// The client draws the preedit itself.
    fn shows_preedit(&self) -> bool {
        self.ibus_caps.is_none_or(|caps| caps & IBUS_CAP_PREEDIT_TEXT != 0)
    }
}

/// Global text input state, stored in TawcState.
pub struct TextInputState {
    /// All active text input instances.
    instances: Vec<Instance>,
    /// Per-instance mutable state.
    instance_state: HashMap<InstanceId, InstanceState>,
    /// The surface that has keyboard focus; its host is the Activity the
    /// keyboard shows on.
    pub focused_surface: Option<WlSurface>,
    /// When `focused_surface` got keyboard focus.
    pub focus_since: Option<std::time::Instant>,
    /// Whether its program has handled that.
    pub focus_reply: FocusReply,
    /// What each Activity was last told about the keyboard button
    /// (x11_text_input.rs `refresh`).
    pub keyboard_button: HashMap<ActivityId, bool>,
    /// What text-input focus names: `focused_surface`, for an X11 window
    /// the stand-in of its program's input-method module, or the IBus
    /// contexts of its process (x11_text_input.rs `target_for`).
    target: Option<Target>,
    /// Activity whose Android keyboard is currently requested visible, and
    /// when it may come up. Tracked by target rather than a boolean so focus
    /// retargets from one Android task to another still produce a
    /// hide(old)+show(new) pair.
    keyboard_target: Option<(ActivityId, KeyboardRaise)>,
    /// Last `(activity_id, input_type, ime_flags)` pushed to Android via
    /// `onContentTypeChanged`. Used to dedupe — `restartInput` tears the
    /// IME's IC down and rebuilds it, so we only call it on real changes.
    last_pushed_input_type: Option<(ActivityId, i32, i32)>,
}

impl TextInputState {
    pub fn new() -> Self {
        Self {
            instances: Vec::new(),
            instance_state: HashMap::new(),
            focused_surface: None,
            focus_since: None,
            focus_reply: FocusReply::default(),
            keyboard_button: HashMap::new(),
            target: None,
            keyboard_target: None,
            last_pushed_input_type: None,
        }
    }

    // --- Instance management ---

    pub fn target(&self) -> Option<&Target> {
        self.target.as_ref()
    }

    fn add_instance(&mut self, ti: Instance) {
        if let Some(target) = &self.target {
            if ti.serves(target) {
                ti.enter(target);
            }
        }
        let mut state = InstanceState::default();
        if let Instance::Ibus { .. } = ti {
            // Until the client says otherwise.
            state.ibus_caps = Some(IBUS_CAP_PREEDIT_TEXT | IBUS_CAP_FOCUS);
        }
        self.instance_state.insert(ti.id(), state);
        self.instances.push(ti);
    }

    fn remove_instance(&mut self, id: &InstanceId, focused_activity_id: Option<&ActivityId>) {
        self.instances.retain(|ti| ti.id() != *id);
        self.instance_state.remove(id);
        self.sync_keyboard_target(focused_activity_id);
    }

    // --- Client request handlers (called from protocol dispatch) ---

    pub fn set_pending_enable(&mut self, id: &InstanceId) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.pending_enable = true;
        }
    }

    pub fn set_pending_disable(&mut self, id: &InstanceId) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.pending_disable = true;
        }
    }

    pub fn set_pending_surrounding(&mut self, id: &InstanceId, text: String, cursor: i32, anchor: i32) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.pending_surrounding = Some(SurroundingText {
                text,
                cursor: cursor.max(0) as usize,
                anchor: anchor.max(0) as usize,
            });
            state.pending_described = true;
        }
    }

    pub fn set_pending_content_type(&mut self, id: &InstanceId, hint: u32, purpose: u32) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.pending_content_hint = hint;
            state.pending_content_purpose = purpose;
            state.pending_plain = says_nothing(hint, purpose);
            state.pending_described |= !state.pending_plain;
        }
    }

    pub fn set_pending_change_cause(&mut self, id: &InstanceId, cause: u32) {
        if let Some(state) = self.instance_state.get_mut(id) {
            // Protocol enum: 0 = input_method, 1 = other
            state.pending_change_cause = if cause == 1 {
                ChangeCause::Other
            } else {
                ChangeCause::InputMethod
            };
        }
    }

    pub fn set_pending_caret(&mut self, id: &InstanceId, rect: CaretRect) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.pending_caret = Some(rect);
            state.pending_described = true;
        }
    }

    /// The client asks for the keyboard (`show_input_panel`, not
    /// double-buffered): the user tapped a text field or opened a search.
    pub fn show_input_panel(&mut self, id: &InstanceId, focused_activity_id: Option<&ActivityId>) {
        if let Some(state) = self.instance_state.get_mut(id) {
            state.asks = true;
            state.moment = Some(KeyboardRaise::Asked);
        }
        self.sync_keyboard_target(focused_activity_id);
    }

    /// Process a commit from the client. Atomically applies all pending state.
    pub fn commit(&mut self, id: &InstanceId, focused_activity_id: Option<&ActivityId>) {
        // Look up the resource up-front so we can emit events outside the
        // mutable borrow on `instance_state` below. Cloning a resource is
        // cheap (refcounted handle).
        let ti = self.instances.iter().find(|t| t.id() == *id).cloned();
        let is_focused_instance = ti
            .as_ref()
            .zip(self.target.as_ref())
            .is_some_and(|(ti, target)| ti.serves(target));

        let version2 = ti.as_ref().is_some_and(|ti| ti.version() >= 2);
        let focus_done = is_focused_instance && self.focus_reply.done();

        let state = match self.instance_state.get_mut(id) {
            Some(s) => s,
            None => return,
        };

        state.commit_count += 1;

        // Apply enable/disable. Per spec, if both are pending, disable wins.
        // enable resets all state from the previous enable/disable cycle.
        let mut just_enabled = false;
        if state.pending_disable {
            state.enabled = false;
            state.surrounding = None;
            state.current_preedit = None;
            state.pending_content_hint = 0;
            state.pending_content_purpose = 0;
            state.pending_caret = None;
            state.pending_described = false;
            state.caret = false;
            state.described = false;
            state.moment = None;
            if is_focused_instance {
                state.wish.disable();
            }
        } else if state.pending_enable {
            state.enabled = true;
            // Per spec: enable resets all associated state.
            state.surrounding = None;
            state.current_preedit = None;
            state.content_hint = 0;
            state.content_purpose = 0;
            state.caret = false;
            state.described = false;
            just_enabled = true;
            if state.pending_plain && state.wish.enable(focus_done) {
                state.described = true;
            }
        }
        state.pending_plain = false;
        state.described |= std::mem::take(&mut state.pending_described);
        if let Some(rect) = state.pending_caret.take() {
            // Qt leaving a text field stays enabled and reports a caret of
            // no size, and no text.
            let text = state.pending_surrounding.as_ref().or(state.surrounding.as_ref());
            if state.caret && rect.2 <= 0 && rect.3 <= 0 && text.is_none_or(|t| t.text.is_empty()) {
                state.described = false;
            }
            state.caret = rect.3 > 0;
            if state.caret && state.last_caret.replace(rect) != Some(rect) && !state.asks && version2 {
                state.moment = Some(KeyboardRaise::Caret);
            }
        }

        // Apply pending content type (defaults to (0, normal) if the
        // client didn't set it this cycle — exactly what enable's reset
        // above produced).
        state.content_hint = state.pending_content_hint;
        state.content_purpose = state.pending_content_purpose;

        // Apply pending surrounding text.
        let change_cause = state.pending_change_cause;
        let mut sync_to_android: Option<(String, i32, i32)> = None;
        // Whether to send a preedit-clearing done event to the client
        // after we drop the borrow on `state`. Set when the client moved
        // the cursor outside IME control while we had an active preedit:
        // GTK keeps rendering preedit at the cursor, so without this,
        // the user's typed-but-not-committed word visually follows the
        // cursor. Clearing matches what every desktop text widget does
        // on click during composition (the in-progress word is dropped).
        let mut clear_client_preedit = false;
        if let Some(surrounding) = state.pending_surrounding.take() {
            let sel_start = crate::text_offset::utf16_before(&surrounding.text, surrounding.cursor) as i32;
            let sel_end = crate::text_offset::utf16_before(&surrounding.text, surrounding.anchor) as i32;

            if change_cause == ChangeCause::Other {
                // The client changed cursor/text outside IME control. Drop our
                // compositor-side preedit tracking so a later defensive
                // finishComposingText from Android cannot re-commit stale text
                // at the new cursor. If the client is still rendering the old
                // preedit, clear it explicitly; we cannot correctly commit it
                // after the cursor has already moved.
                if state.current_preedit.take().is_some() {
                    clear_client_preedit = true;
                }
            }

            sync_to_android = Some((surrounding.text.clone(), sel_start, sel_end));
            state.surrounding = Some(surrounding);
        } else if just_enabled {
            // Client enabled without first reporting surrounding text; treat
            // the editor as empty for Android-side mirroring purposes.
            sync_to_android = Some((String::new(), 0, 0));
        }

        // Reset pending state.
        state.pending_enable = false;
        state.pending_disable = false;
        state.pending_change_cause = ChangeCause::default();
        state.pending_content_hint = 0;
        state.pending_content_purpose = 0;
        let enabled_now = state.enabled;
        let commit_count = state.commit_count;
        let shows_preedit = state.shows_preedit();

        // End of borrow on `state`; do JNI calls outside the &mut.
        if enabled_now && is_focused_instance {
            if let Some((text, sel_start, sel_end)) = sync_to_android {
                // Mirror the Wayland client's text into the Android Editable
                // so Gboard's queries match the editor's truth, and (inside
                // updateFromCompositor) poke IMM so the IME drops any
                // composing region and refreshes its cached selection. One
                // round-trip handles both for every cause — `cause=other`
                // just means the IME also needs to drop its prediction model.
                //
                // `authoritative` marks reports the Kotlin side must apply
                // even mid-composition (it otherwise ignores possible echoes
                // of our own preedit, see updateFromCompositor):
                //  - cause=other: the protocol's explicit out-of-band-change
                //    signal; dropping the composition is correct.
                //  - enable-cycle reports: enable resets all instance state,
                //    so an echo is structurally impossible — and the Kotlin
                //    IC may still hold a preedit-active flag from a previous
                //    instance/focus (leave() only resets compositor state).
                //    Without this bit, that stale flag would suppress the
                //    fresh field's initial resync and a live IME could land
                //    its in-flight word in the newly focused window.
                let authoritative = change_cause == ChangeCause::Other || just_enabled;
                if let Some(activity_id) = focused_activity_id {
                    update_editable_text(activity_id, &text, sel_start, sel_end, authoritative);
                }
            }
        }

        // Push EditorInfo to Android (deduped). Drives the IME's keyboard
        // layout — URL bars get the URL keyboard, etc.
        self.push_focused_input_type_if_changed(focused_activity_id);

        // Tell the client to drop its preedit if the cursor moved out-of-band
        // while we had one tracked. This is reactive cleanup: unlike the old
        // touch-down path, it only runs after the client reports a non-IME
        // state change.
        if clear_client_preedit {
            if let Some(ti) = ti {
                ti.preedit_string(None, 0, 0, shows_preedit);
                ti.done(commit_count);
            }
        }

        // Update keyboard visibility based on whether any instance is enabled.
        self.sync_keyboard_target(focused_activity_id);
    }

    /// Compute the Android EditorInfo for whichever instance is focused
    /// and enabled, and push it (deduped). No-op when no focused instance
    /// is enabled — we leave the last value cached so the next time the
    /// IME comes up it sees something sensible.
    fn push_focused_input_type_if_changed(&mut self, focused_activity_id: Option<&ActivityId>) {
        let Some(activity_id) = focused_activity_id else {
            return;
        };
        let Some(target) = &self.target else {
            return;
        };
        let resolved = self.instances.iter().find_map(|ti| {
            if !ti.serves(target) {
                return None;
            }
            let inst = self.instance_state.get(&ti.id())?;
            if !inst.enabled {
                return None;
            }
            Some(wayland_content_to_android_input_type(inst.content_hint, inst.content_purpose))
        });
        if let Some(t) = resolved {
            let next = (activity_id.clone(), t.0, t.1);
            if self.last_pushed_input_type.as_ref() != Some(&next) {
                push_input_type_to_android(activity_id, t.0, t.1);
                self.last_pushed_input_type = Some(next);
            }
        }
    }

    /// Where `surface`'s text cursor is in it (top and bottom), if its
    /// program says so.
    pub fn caret_in(&self, surface: &WlSurface) -> Option<(f64, f64)> {
        if self.target != Some(Target::Surface(surface.clone())) {
            return None;
        }
        let inst = self.instance_state.get(&self.focused_enabled_instance()?.id())?;
        let (_, y, _, h) = inst.last_caret.filter(|_| inst.caret)?;
        Some((y as f64, (y + h) as f64))
    }

    /// The focused client's enabled text input, if it wants a keyboard.
    fn focused_enabled_instance(&self) -> Option<&Instance> {
        let target = self.target.as_ref()?;
        self.instances.iter().find(|ti| {
            ti.serves(target)
                && self.instance_state.get(&ti.id()).is_some_and(|inst| {
                    inst.enabled
                        // Version 1 without a word about a field: Qt with none focused.
                        && (inst.described || ti.version() >= 2 || matches!(ti, Instance::Ibus { .. }))
                        && inst.content_hint & wayland_content::HINT_ON_SCREEN_INPUT_PROVIDED == 0
                })
        })
    }

    /// When a tap raises the keyboard for `ti`. A version 1 client can't
    /// tell us which tap meant a text field, so any tap does. A version 2
    /// client can, and GTK 4 depends on it: an app with type-to-search
    /// enables text input for its whole window, with an empty caret
    /// rectangle until the search field was used and a stale one after.
    fn keyboard_raise(&self, ti: &Instance) -> KeyboardRaise {
        if ti.version() < 2 {
            return KeyboardRaise::Tap;
        }
        match self.instance_state.get(&ti.id()) {
            Some(inst) if inst.caret => KeyboardRaise::Click,
            _ => KeyboardRaise::Never,
        }
    }

    /// Show/hide Android keyboard to match the focused enabled text input.
    /// The target Activity is part of the state so focus changes between
    /// Android tasks retarget the IME even when text-input remains enabled.
    fn sync_keyboard_target(&mut self, focused_activity_id: Option<&ActivityId>) {
        let ti = self.focused_enabled_instance();
        let instance = ti.map(|ti| ti.id());
        let desired = focused_activity_id
            .cloned()
            .zip(ti.map(|ti| self.keyboard_raise(ti)));
        if self.keyboard_target != desired {
            if let Some((old, _)) = self.keyboard_target.take() {
                if desired.as_ref().is_none_or(|(new, _)| *new != old) {
                    hide_keyboard(&old);
                }
            }
            if let Some((new, raise)) = desired.as_ref() {
                show_keyboard(new, *raise);
            }
            self.keyboard_target = desired;
        }

        let Some((activity_id, _)) = self.keyboard_target.as_ref() else {
            return;
        };
        if let Some(inst) = instance.and_then(|id| self.instance_state.get_mut(&id)) {
            if let Some(moment) = inst.moment.take() {
                show_keyboard(activity_id, moment);
            }
        }
    }

    // --- Focus management ---

    fn enter(&mut self, target: &Target) {
        self.target = Some(target.clone());
        for ti in &self.instances {
            if ti.serves(target) {
                ti.enter(target);
            }
        }
        // No content-type push here: the protocol requires the client to
        // re-enable + re-set state after enter, so any push at this point
        // would race the client's still-pending requests. The next commit
        // on the freshly-enabled instance does the push.
    }

    fn leave(&mut self, target: &Target) {
        for ti in &self.instances {
            if !ti.serves(target) {
                continue;
            }
            // Spec: leave invalidates per-instance state. Mirror that
            // server-side so a re-enter doesn't see stale `enabled` /
            // surrounding / content_type from before the focus change.
            // Preserve `commit_count` — it's the protocol's monotonic
            // `done(serial)` source, not per-cycle state.
            if let Some(inst) = self.instance_state.get_mut(&ti.id()) {
                if inst.current_preedit.take().is_some() {
                    ti.preedit_string(None, 0, 0, inst.shows_preedit());
                    ti.done(inst.commit_count);
                }
                inst.enabled = false;
                inst.surrounding = None;
                inst.content_hint = 0;
                inst.content_purpose = 0;
                inst.pending_enable = false;
                inst.pending_disable = false;
                inst.pending_surrounding = None;
                inst.pending_change_cause = ChangeCause::default();
                inst.pending_content_hint = 0;
                inst.pending_content_purpose = 0;
                inst.pending_caret = None;
                inst.pending_described = false;
                inst.pending_plain = false;
                inst.caret = false;
                inst.described = false;
                inst.moment = None;
            }
            ti.leave(target);
        }
        if self.target.as_ref() == Some(target) {
            self.target = None;
        }
    }

    /// Keyboard focus moved to `new_focus`, and text-input focus to
    /// `new_target` (the same surface, an X11 window's stand-in, or its
    /// process's IBus contexts). Two X11 windows of one program share the
    /// stand-in, so moving between them leaves the module's text input
    /// alone: GTK focus inside the program says which field takes input.
    /// IBus targets name the window too, so moving to another window of
    /// the process drops IBus focus until the client sends `FocusIn` for
    /// it: Qt sends no `FocusOut` when focus moves to a widget without
    /// text input.
    pub fn update_focus(
        &mut self,
        new_focus: Option<&WlSurface>,
        new_target: Option<&Target>,
        focused_activity_id: Option<&ActivityId>,
    ) {
        if self.focused_surface.as_ref() != new_focus {
            self.focus_since = new_focus.map(|_| std::time::Instant::now());
        }
        self.focused_surface = new_focus.cloned();
        if self.target.as_ref() != new_target {
            if let Some(old) = self.target.clone() {
                self.leave(&old);
            }
            if let Some(new) = new_target {
                self.enter(new);
            }
        }
        self.sync_keyboard_target(focused_activity_id);
    }

    /// Give `ch` to the text field that takes the keyboard's text. False if
    /// there is none.
    pub fn commit_char(&mut self, ch: char) -> bool {
        let Some(target) = &self.target else { return false };
        let takes = self.instances.iter().any(|ti| {
            ti.serves(target) && self.instance_state.get(&ti.id()).is_some_and(|inst| inst.enabled)
        });
        if takes {
            self.handle_android_event(TextInputEvent::CommitString {
                text: ch.to_string(),
                delete_before: 0,
                delete_after: 0,
            });
        }
        takes
    }

    // --- Android IME event handling ---

    /// Handle an incoming text input event from Android and send protocol
    /// events to the focused Wayland client.
    pub fn handle_android_event(&mut self, event: TextInputEvent) {
        let target = match &self.target {
            Some(t) => t,
            None => return,
        };

        for ti in &self.instances {
            if !ti.serves(target) {
                continue;
            }

            let inst = match self.instance_state.get_mut(&ti.id()) {
                Some(s) => s,
                None => continue,
            };

            if !inst.enabled {
                continue;
            }

            match &event {
                TextInputEvent::CommitString { text, delete_before, delete_after } => {
                    // If the IME is replacing a setComposingRegion span (still
                    // committed text on Wayland), we get non-zero deltas.
                    // Apply them as `delete_surrounding_text` in the SAME
                    // done() cycle as the commit_string — the protocol's
                    // atomic delete-then-insert is what keeps the client from
                    // firing a `set_surrounding_text(cause=other)` between
                    // the delete and the commit (which would land in our
                    // preedit-clearing logic and undo the IME's commit).
                    //
                    // Standalone deleteSurroundingText (Gboard's plain
                    // backspace) does NOT come through here — the IC
                    // translates it to wl_keyboard Backspaces at the source,
                    // see TawcInputConnection.deleteSurroundingText.
                    let (before_bytes, after_bytes) = utf16_units_to_bytes(
                        inst.surrounding.as_ref(),
                        *delete_before,
                        *delete_after,
                    );
                    if before_bytes > 0 || after_bytes > 0 {
                        ti.delete_surrounding_text(before_bytes, after_bytes);
                    }
                    // Per done ordering: existing preedit is replaced by the
                    // cursor (step 1), surrounding text is deleted relative
                    // to that cursor (step 2), then the commit string is
                    // inserted (step 3). Sending preedit_string(None) is
                    // explicit and idempotent — clients that miss the
                    // automatic step-1 still get the right outcome.
                    ti.preedit_string(None, 0, 0, inst.shows_preedit() && inst.current_preedit.is_some());
                    ti.commit_string(Some(text.clone()));
                    inst.current_preedit = None;
                }
                TextInputEvent::SetPreeditString { text, delete_before, delete_after } => {
                    // Same atomic delete-then-replace as CommitString, but
                    // the new content lands as preedit overlay rather than
                    // committed text.
                    let (before_bytes, after_bytes) = utf16_units_to_bytes(
                        inst.surrounding.as_ref(),
                        *delete_before,
                        *delete_after,
                    );
                    if before_bytes > 0 || after_bytes > 0 {
                        ti.delete_surrounding_text(before_bytes, after_bytes);
                    }
                    if text.is_empty() {
                        // Empty composing text means "clear preedit" in the
                        // Android model. Map it to preedit_string(None).
                        ti.preedit_string(None, 0, 0, inst.shows_preedit());
                        inst.current_preedit = None;
                    } else {
                        // Caret at end of preedit (cursor_begin == cursor_end == byte_len).
                        let len = text.len() as i32;
                        ti.preedit_string(Some(text.clone()), len, len, inst.shows_preedit());
                        inst.current_preedit = Some(text.clone());
                    }
                }
                TextInputEvent::FinishComposingText => {
                    // Finalize current composing text: commit it as final,
                    // then clear the preedit. Done ordering means the client
                    // first removes the existing preedit, then inserts the
                    // commit string in its place — net effect: preedit becomes
                    // permanent text.
                    //
                    // current_preedit is cleared whenever the client
                    // independently finalizes its preedit (cursor moved
                    // by touch, etc.), so a stale finishComposingText after
                    // a click no-ops here instead of duplicating text.
                    let Some(preedit) = inst.current_preedit.take() else {
                        continue;
                    };
                    // IBus takes the preedit away before the commit, as an
                    // engine does; a client that doesn't show preedit gets
                    // the word only now.
                    if let Instance::Ibus { .. } = ti {
                        ti.preedit_string(None, 0, 0, inst.shows_preedit());
                    }
                    if !preedit.is_empty() {
                        ti.commit_string(Some(preedit));
                    }
                    if let Instance::Wayland(_) = ti {
                        ti.preedit_string(None, 0, 0, true);
                    }
                }
                TextInputEvent::KeyPress { .. } | TextInputEvent::KeyState { .. } | TextInputEvent::Ibus(_) => {
                    unreachable!("keyboard and IBus events handled in event_loop.rs")
                }
            }

            ti.done(inst.commit_count);
        }
    }

    /// Clean up instances for dead resources.
    pub fn cleanup(&mut self, focused_activity_id: Option<&ActivityId>) {
        let dead_ids: Vec<_> = self.instances.iter()
            .filter(|ti| !ti.is_alive())
            .map(|ti| ti.id())
            .collect();
        if dead_ids.is_empty() {
            return;
        }
        for id in &dead_ids {
            self.instance_state.remove(id);
        }
        self.instances.retain(|ti| ti.is_alive());
        self.sync_keyboard_target(focused_activity_id);
    }

    // --- Wayland and IBus clients ---

    pub fn add_wayland_instance(&mut self, ti: ZwpTextInputV3) {
        self.add_instance(Instance::Wayland(ti));
    }

    pub fn remove_wayland_instance(&mut self, id: ObjectId, focused_activity_id: Option<&ActivityId>) {
        self.remove_instance(&InstanceId::Wayland(id), focused_activity_id);
    }

    /// The process `pid` talks to us through IBus.
    pub fn has_ibus(&self, pid: u32) -> bool {
        self.instances.iter().any(|ti| matches!(ti, Instance::Ibus { pid: p, .. } if *p == pid))
    }

    /// `surface`'s client has a Wayland text input.
    pub fn has_wayland_instance(&self, surface: &WlSurface) -> bool {
        let target = Target::Surface(surface.clone());
        self.instances.iter().any(|ti| matches!(ti, Instance::Wayland(_)) && ti.serves(&target))
    }

    /// An IBus client's call. Each call is a commit of its own, with the
    /// content type the client set last.
    pub fn ibus_event(&mut self, event: IbusEvent, focused_activity_id: Option<&ActivityId>) {
        match event {
            IbusEvent::Created { id, pid } => self.add_instance(Instance::Ibus { id, pid }),
            IbusEvent::Destroyed { id } => self.remove_instance(&InstanceId::Ibus(id), focused_activity_id),
            IbusEvent::BusGone { bus } => {
                let gone: Vec<_> = self
                    .instances
                    .iter()
                    .filter_map(|ti| match ti {
                        Instance::Ibus { id, .. } if id.bus == bus => Some(ti.id()),
                        _ => None,
                    })
                    .collect();
                for id in gone {
                    self.remove_instance(&id, focused_activity_id);
                }
            }
            IbusEvent::Focus { id, focused } => {
                let key = InstanceId::Ibus(id);
                if focused {
                    // One context of a process has focus at a time, as in IBus.
                    let pid = self.instances.iter().find_map(|ti| match ti {
                        Instance::Ibus { id: i, pid } if *i == id => Some(*pid),
                        _ => None,
                    });
                    let others: Vec<_> = self
                        .instances
                        .iter()
                        .filter(|ti| matches!(ti, Instance::Ibus { id: i, pid: p } if *i != id && Some(*p) == pid))
                        .map(|ti| ti.id())
                        .filter(|k| self.instance_state.get(k).is_some_and(|s| s.enabled))
                        .collect();
                    for other in others {
                        self.set_pending_disable(&other);
                        self.ibus_commit(&other, focused_activity_id);
                    }
                    // FocusIn again in a focused context is a new field:
                    // enable resets the state, as for a Wayland client.
                    self.set_pending_enable(&key);
                } else {
                    self.set_pending_disable(&key);
                }
                self.ibus_commit(&key, focused_activity_id);
            }
            IbusEvent::Reset { id } => {
                // Like the user moving the caret: ends Android's
                // composition. IBus contexts report no surrounding text, so
                // the editor mirror is empty.
                let key = InstanceId::Ibus(id);
                if self.instance_state.get(&key).is_some_and(|s| s.enabled) {
                    self.set_pending_surrounding(&key, String::new(), 0, 0);
                    self.set_pending_change_cause(&key, 1);
                    self.ibus_commit(&key, focused_activity_id);
                }
            }
            IbusEvent::Capabilities { id, caps } => {
                if let Some(state) = self.instance_state.get_mut(&InstanceId::Ibus(id)) {
                    state.ibus_caps = Some(caps);
                }
            }
            IbusEvent::ContentType { id, purpose, hints } => {
                let key = InstanceId::Ibus(id);
                let Some(state) = self.instance_state.get_mut(&key) else {
                    return;
                };
                state.ibus_content = ibus_content_to_wayland(purpose, hints);
                if state.enabled {
                    self.ibus_commit(&key, focused_activity_id);
                }
            }
        }
    }

    fn ibus_commit(&mut self, key: &InstanceId, focused_activity_id: Option<&ActivityId>) {
        if let Some(state) = self.instance_state.get_mut(key) {
            (state.pending_content_hint, state.pending_content_purpose) = state.ibus_content;
        }
        self.commit(key, focused_activity_id);
    }
}

/// IBus's content type (GTK's `GtkInputPurpose` and `GtkInputHints`
/// numbers) as text-input v3 `(hint, purpose)`, as GTK's own Wayland
/// module translates them.
fn ibus_content_to_wayland(purpose: u32, hints: u32) -> (u32, u32) {
    use wayland_content::*;
    // GTK: SPELLCHECK 1, NO_SPELLCHECK 2, WORD_COMPLETION 4, LOWERCASE 8,
    // UPPERCASE_CHARS 16, UPPERCASE_WORDS 32, UPPERCASE_SENTENCES 64,
    // INHIBIT_OSK 128, ..., PRIVATE 2048.
    let mut hint = 0;
    if hints & 1 != 0 {
        hint |= HINT_SPELLCHECK;
    }
    if hints & 4 != 0 {
        hint |= HINT_COMPLETION;
    }
    if hints & 8 != 0 {
        hint |= HINT_LOWERCASE;
    }
    if hints & 16 != 0 {
        hint |= HINT_UPPERCASE;
    }
    if hints & 32 != 0 {
        hint |= HINT_TITLECASE;
    }
    if hints & 64 != 0 {
        hint |= HINT_AUTO_CAPITALIZATION;
    }
    if hints & 128 != 0 {
        hint |= HINT_ON_SCREEN_INPUT_PROVIDED;
    }
    if hints & 2048 != 0 {
        hint |= HINT_SENSITIVE_DATA;
    }
    // GTK's purposes match text-input v3's up to PIN (9); its TERMINAL
    // (10) is v3's 13.
    let purpose = match purpose {
        0..=9 => purpose,
        10 => P_TERMINAL,
        _ => 0,
    };
    if purpose == P_PASSWORD || purpose == P_PIN {
        hint |= HINT_HIDDEN_TEXT | HINT_SENSITIVE_DATA;
    }
    (hint, purpose)
}

// ---------------------------------------------------------------------------
// Utilities
// ---------------------------------------------------------------------------

/// Map a text-input-v3 `(content_hint, content_purpose)` pair to an
/// Android `(EditorInfo.inputType, imeOptions-flags)` pair.
///
/// `inputType` follows Android's class+variation+flags layout (see
/// `android.text.InputType` constants). `ime_flags` is just the subset of
/// `imeOptions` flags the compositor wants forced on; the activity OR's
/// them with its base options (`IME_FLAG_NO_FULLSCREEN | IME_ACTION_NONE`).
fn wayland_content_to_android_input_type(hint: u32, purpose: u32) -> (i32, i32) {
    use android_input_type::*;
    use wayland_content::*;

    let mut input_type = match purpose {
        P_DIGITS => TYPE_CLASS_NUMBER,
        P_NUMBER => TYPE_CLASS_NUMBER | TYPE_NUMBER_FLAG_SIGNED | TYPE_NUMBER_FLAG_DECIMAL,
        P_PIN    => TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD,
        P_PHONE  => TYPE_CLASS_PHONE,
        P_DATE   => TYPE_CLASS_DATETIME | TYPE_DATETIME_VARIATION_DATE,
        P_TIME   => TYPE_CLASS_DATETIME | TYPE_DATETIME_VARIATION_TIME,
        P_DATETIME => TYPE_CLASS_DATETIME,
        P_URL    => TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_URI,
        P_EMAIL  => TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        P_NAME   => TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PERSON_NAME,
        // Spec says "combine with sensitive_data hint" but most clients
        // won't bother; mask unconditionally — leaking the chars onscreen
        // is the worse default. Use VISIBLE_PASSWORD only for non-password
        // purposes that explicitly request hidden display below.
        P_PASSWORD => TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD,
        // Terminal: kill suggestions/autocorrect; commands aren't English.
        P_TERMINAL => TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        // normal, alpha (Android doesn't have an alpha-only text class —
        // best we can do is plain text and let the IME's language layout
        // sort it out), and anything we don't recognise.
        _ => TYPE_CLASS_TEXT,
    };

    let hidden = (hint & HINT_HIDDEN_TEXT) != 0;

    // Hint-derived flags only meaningful for TEXT-class fields.
    if (input_type & TYPE_MASK_CLASS) == TYPE_CLASS_TEXT {
        if (hint & HINT_AUTO_CAPITALIZATION) != 0 {
            input_type |= TYPE_TEXT_FLAG_CAP_SENTENCES;
        }
        if (hint & HINT_UPPERCASE) != 0 {
            input_type |= TYPE_TEXT_FLAG_CAP_CHARACTERS;
        }
        if (hint & HINT_TITLECASE) != 0 {
            input_type |= TYPE_TEXT_FLAG_CAP_WORDS;
        }
        if (hint & HINT_SPELLCHECK) != 0 {
            input_type |= TYPE_TEXT_FLAG_AUTO_CORRECT;
        }
        if (hint & HINT_COMPLETION) != 0 {
            input_type |= TYPE_TEXT_FLAG_AUTO_COMPLETE;
        }
        if (hint & HINT_MULTILINE) != 0 {
            input_type |= TYPE_TEXT_FLAG_MULTI_LINE;
        }
        // hidden_text on a non-password field still wants suggestions off
        // (the IME would otherwise leak the hidden chars to its dictionary).
        if hidden && purpose != P_PASSWORD && purpose != P_PIN {
            input_type |= TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        }
    }

    let mut ime_flags = 0;
    // Stop the IME from learning typed text into its dictionary for any
    // password/PIN field, even when the client forgot the spec-mandated
    // `sensitive_data` companion hint.
    if (hint & HINT_SENSITIVE_DATA) != 0 || purpose == P_PASSWORD || purpose == P_PIN {
        ime_flags |= IME_FLAG_NO_PERSONALIZED_LEARNING;
    }

    (input_type, ime_flags)
}

/// Android `android.text.InputType` + `EditorInfo` constants used by the
/// content-type mapping. Names match the Java symbols verbatim so a grep
/// for the Android constant lands here.
#[allow(dead_code, non_upper_case_globals)]
mod android_input_type {
    pub const TYPE_MASK_CLASS: i32                  = 0x0000_000f;
    pub const TYPE_CLASS_TEXT: i32                  = 0x0000_0001;
    pub const TYPE_CLASS_NUMBER: i32                = 0x0000_0002;
    pub const TYPE_CLASS_PHONE: i32                 = 0x0000_0003;
    pub const TYPE_CLASS_DATETIME: i32              = 0x0000_0004;

    pub const TYPE_TEXT_VARIATION_URI: i32          = 0x0000_0010;
    pub const TYPE_TEXT_VARIATION_EMAIL_ADDRESS: i32 = 0x0000_0020;
    pub const TYPE_TEXT_VARIATION_PERSON_NAME: i32  = 0x0000_0060;
    pub const TYPE_TEXT_VARIATION_PASSWORD: i32     = 0x0000_0080;

    pub const TYPE_TEXT_FLAG_CAP_CHARACTERS: i32    = 0x0000_1000;
    pub const TYPE_TEXT_FLAG_CAP_WORDS: i32         = 0x0000_2000;
    pub const TYPE_TEXT_FLAG_CAP_SENTENCES: i32     = 0x0000_4000;
    pub const TYPE_TEXT_FLAG_AUTO_CORRECT: i32      = 0x0000_8000;
    pub const TYPE_TEXT_FLAG_AUTO_COMPLETE: i32     = 0x0001_0000;
    pub const TYPE_TEXT_FLAG_MULTI_LINE: i32        = 0x0002_0000;
    pub const TYPE_TEXT_FLAG_NO_SUGGESTIONS: i32    = 0x0008_0000;

    pub const TYPE_NUMBER_VARIATION_PASSWORD: i32   = 0x0000_0010;
    pub const TYPE_NUMBER_FLAG_SIGNED: i32          = 0x0000_1000;
    pub const TYPE_NUMBER_FLAG_DECIMAL: i32         = 0x0000_2000;

    pub const TYPE_DATETIME_VARIATION_DATE: i32     = 0x0000_0010;
    pub const TYPE_DATETIME_VARIATION_TIME: i32     = 0x0000_0020;

    pub const IME_FLAG_NO_PERSONALIZED_LEARNING: i32 = 0x0100_0000;
}

/// `text-input-v3` `content_hint` bitfield + `content_purpose` enum.
#[allow(dead_code)]
mod wayland_content {
    pub const HINT_COMPLETION: u32          = 0x001;
    pub const HINT_SPELLCHECK: u32          = 0x002;
    pub const HINT_AUTO_CAPITALIZATION: u32 = 0x004;
    pub const HINT_LOWERCASE: u32           = 0x008;
    pub const HINT_UPPERCASE: u32           = 0x010;
    pub const HINT_TITLECASE: u32           = 0x020;
    pub const HINT_HIDDEN_TEXT: u32         = 0x040;
    pub const HINT_SENSITIVE_DATA: u32      = 0x080;
    pub const HINT_MULTILINE: u32           = 0x200;
    /// Version 2: the client has its own keypad for the field (GTK's
    /// `INHIBIT_OSK`).
    pub const HINT_ON_SCREEN_INPUT_PROVIDED: u32 = 0x400;

    pub const P_DIGITS: u32   = 2;
    pub const P_NUMBER: u32   = 3;
    pub const P_PHONE: u32    = 4;
    pub const P_URL: u32      = 5;
    pub const P_EMAIL: u32    = 6;
    pub const P_NAME: u32     = 7;
    pub const P_PASSWORD: u32 = 8;
    pub const P_PIN: u32      = 9;
    pub const P_DATE: u32     = 10;
    pub const P_TIME: u32     = 11;
    pub const P_DATETIME: u32 = 12;
    pub const P_TERMINAL: u32 = 13;
}

/// Convert Android UTF-16 code-unit counts (before/after cursor) to UTF-8
/// byte counts, using the client's stored surrounding text. Falls back to
/// 1:1 mapping (ASCII assumption) if no surrounding text is available.
///
/// Used only by the combined commit-or-preedit-with-delete path
/// (Gboard's `setComposingRegion` + `commitText`/`setComposingText`
/// "tap to retype" replace). Standalone `deleteSurroundingText` is
/// translated to wl_keyboard Backspace key events at the IC layer
/// before reaching the channel — see `TawcInputConnection`.
///
/// Critical for non-BMP characters (emoji, etc.): a single emoji is 1 Rust
/// `char` but 2 UTF-16 code units and 4 UTF-8 bytes. Android's
/// `setComposingText("X", 2, 0)` to replace an emoji must become a
/// `delete_surrounding_text(4, 0)` on the wire.
fn utf16_units_to_bytes(
    surrounding: Option<&SurroundingText>,
    before_units: u32,
    after_units: u32,
) -> (u32, u32) {
    let st = match surrounding {
        Some(st) => st,
        None => {
            // No surrounding text from client; assume 1 byte == 1 UTF-16 unit
            // (true for ASCII). Wrong for non-ASCII but we have nothing to
            // measure against.
            return (before_units, after_units);
        }
    };
    crate::text_offset::bytes_around(&st.text, st.cursor, before_units, after_units)
}


// ---------------------------------------------------------------------------
// Protocol dispatch: zwp_text_input_manager_v3
// ---------------------------------------------------------------------------

impl GlobalDispatch<ZwpTextInputManagerV3, ()> for TawcState {
    fn bind(
        _state: &mut Self,
        _handle: &DisplayHandle,
        _client: &Client,
        resource: New<ZwpTextInputManagerV3>,
        _global_data: &(),
        data_init: &mut DataInit<'_, Self>,
    ) {
        data_init.init(resource, ());
    }
}

impl Dispatch<ZwpTextInputManagerV3, ()> for TawcState {
    fn request(
        state: &mut Self,
        _client: &Client,
        _resource: &ZwpTextInputManagerV3,
        request: zwp_text_input_manager_v3::Request,
        _data: &(),
        _dhandle: &DisplayHandle,
        data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            zwp_text_input_manager_v3::Request::GetTextInput { id, seat: _ } => {
                let ti = data_init.init(id, TextInputData);
                state.text_input_state.add_wayland_instance(ti);
            }
            zwp_text_input_manager_v3::Request::Destroy => {}
        }
    }
}

// ---------------------------------------------------------------------------
// Protocol dispatch: zwp_text_input_v3
// ---------------------------------------------------------------------------

impl Dispatch<ZwpTextInputV3, TextInputData> for TawcState {
    fn request(
        state: &mut Self,
        _client: &Client,
        resource: &ZwpTextInputV3,
        request: zwp_text_input_v3::Request,
        _data: &TextInputData,
        _dhandle: &DisplayHandle,
        _data_init: &mut DataInit<'_, Self>,
    ) {
        let id = InstanceId::Wayland(resource.id());
        match request {
            zwp_text_input_v3::Request::Enable => {
                state.text_input_state.set_pending_enable(&id);
            }
            zwp_text_input_v3::Request::Disable => {
                state.text_input_state.set_pending_disable(&id);
            }
            zwp_text_input_v3::Request::SetSurroundingText { text, cursor, anchor } => {
                state.text_input_state.set_pending_surrounding(&id, text, cursor, anchor);
            }
            zwp_text_input_v3::Request::SetTextChangeCause { cause } => {
                state.text_input_state.set_pending_change_cause(&id, cause.into());
            }
            zwp_text_input_v3::Request::SetContentType { hint, purpose } => {
                state.text_input_state.set_pending_content_type(&id, hint.into(), purpose.into());
            }
            zwp_text_input_v3::Request::SetCursorRectangle { x, y, width, height } => {
                state.text_input_state.set_pending_caret(&id, (x, y, width, height));
            }
            zwp_text_input_v3::Request::ShowInputPanel => {
                let focused_activity_id = state
                    .text_input_state
                    .focused_surface
                    .as_ref()
                    .and_then(|surface| state.desktop.host_for_surface(surface));
                state.text_input_state.show_input_panel(&id, focused_activity_id.as_ref());
            }
            // No client sends it yet, and the protocol lets us ignore it:
            // the keyboard goes down with disable.
            zwp_text_input_v3::Request::HideInputPanel => {}
            zwp_text_input_v3::Request::Commit => {
                let focused_activity_id = state
                    .text_input_state
                    .focused_surface
                    .as_ref()
                    .and_then(|surface| state.desktop.host_for_surface(surface));
                state.text_input_state.commit(&id, focused_activity_id.as_ref());
                if let Some(host_id) = focused_activity_id {
                    state.follow_caret(&host_id);
                }
            }
            zwp_text_input_v3::Request::Destroy => {
                let focused_activity_id = state
                    .text_input_state
                    .focused_surface
                    .as_ref()
                    .and_then(|surface| state.desktop.host_for_surface(surface));
                state.text_input_state.remove_wayland_instance(resource.id(), focused_activity_id.as_ref());
            }
            _ => {}
        }
    }
}
