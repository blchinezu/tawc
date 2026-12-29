//! Pointer emulation: what touchscreen input does to `wl_pointer`.
//! See notes/input.md ("Pointer emulation").
//!
//! - `None`: touch is `wl_touch` only.
//! - `Hover`: also puts the pointer (no buttons) under the first finger.
//!   The pointer entering before the first tap fixes GTK3's cold menubar
//!   path. In a swipe it follows the finger only in GTK 3, where some code
//!   polls the client pointer instead of reading touch events (Nemo's
//!   rubberband), and leaves otherwise. A finger that rests and then moves
//!   drags like a mouse (notes/drag-and-drop.md).
//! - `Full`: no `wl_touch` at all. A tap clicks, a drag holds the left
//!   button, a long press without moving right-clicks.
//!
//! The global setting applies unless the window's entry has an override
//! (the launcher editor's "Override pointer emulation"). It attaches to the
//! host: at the launch, which covers handoffs to an already-running instance
//! and X11 windows, and from Kotlin, which knows the window's entry and
//! edits of it. Windows no entry is known for get that of the launched
//! program's session, so every window of its process tree has one.

use std::collections::HashMap;
use std::time::Instant;

use log::info;
use smithay::reexports::calloop::RegistrationToken;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::Resource;
use smithay::utils::{Logical, Point};

use crate::compositor::TawcState;
use crate::host::ActivityId;
pub use crate::pointer_mode::Mode;
use crate::pointer_mode::Modes;

/// What one touch slot is doing, fixed at down.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Gesture {
    /// Plain `wl_touch`; `hover` when it also drives the pointer.
    Touch { hover: bool },
    /// Drives the pointer as a mouse ([`State::full`]).
    Full,
    /// Was a `Touch`, rested, and now drags as a mouse ([`State::drag`]).
    Drag,
    /// A second finger on a `Full` window or during a `Drag`: dropped.
    Ignored,
}

/// The one live `Full` gesture.
pub struct FullGesture {
    pub slot: i32,
    pub host: ActivityId,
    /// Down point, screen (host logical) coordinates.
    pub down: Point<f64, Logical>,
    /// Left button is held (the finger moved past the slop).
    pub pressed: bool,
    /// The long-press right click already fired; the lift does nothing.
    pub long_pressed: bool,
    pub timer: Option<RegistrationToken>,
}

/// The one finger that is down, until it moves: it may become a drag.
pub struct Hold {
    pub slot: i32,
    pub host: ActivityId,
    /// Down point, screen (host logical) coordinates, and its event time.
    pub down: Point<f64, Logical>,
    pub time: u32,
    pub since: Instant,
    /// Popups that were open already.
    pub popups: Vec<WlSurface>,
}

/// The one live `Drag` gesture.
pub struct FingerDrag {
    pub hold: Hold,
    /// Where the finger is, and the event time.
    pub at: Point<f64, Logical>,
    pub time: u32,
    pub start: crate::hold_drag::Start,
    /// Left button is held.
    pub pressed: bool,
}

pub struct State {
    pub modes: Modes,
    pub gestures: HashMap<i32, Gesture>,
    pub full: Option<FullGesture>,
    pub hold: Option<Hold>,
    pub drag: Option<FingerDrag>,
    /// Mode the last touch on a window resolved to, and how many there
    /// were, for `query-state`.
    pub last_touch: Option<Mode>,
    pub touch_downs: u64,
}

impl State {
    pub fn new(global: Mode) -> Self {
        Self {
            modes: Modes { global, ..Default::default() },
            gestures: HashMap::new(),
            full: None,
            hold: None,
            drag: None,
            last_touch: None,
            touch_downs: 0,
        }
    }

    /// Slot the hover pointer follows, if any.
    pub fn hover_slot(&self) -> Option<i32> {
        self.gestures
            .iter()
            .find(|(_, g)| **g == Gesture::Touch { hover: true })
            .map(|(slot, _)| *slot)
    }
}

impl TawcState {
    pub fn set_pointer_emulation(&mut self, mode: Mode) {
        if self.pointer_emulation.modes.global == mode {
            return;
        }
        self.pointer_emulation.modes.global = mode;
        self.sync_pointer_capability();
        info!("pointer emulation: {}", mode.name());
    }

    /// A launch's session is known: its windows get `mode`, or the global
    /// setting when `None`. Overwrites, so a reused session id doesn't
    /// inherit a dead program's override.
    pub fn set_session_pointer_emulation(&mut self, sid: i32, mode: Option<Mode>) {
        match mode {
            Some(mode) => self.pointer_emulation.modes.sessions.insert(sid, mode),
            None => self.pointer_emulation.modes.sessions.remove(&sid),
        };
        self.sync_pointer_capability();
    }

    /// The window on `host` gets `mode`, or the global setting when `None`,
    /// whatever its program was launched with.
    pub fn set_host_pointer_emulation(&mut self, host: &ActivityId, mode: Option<Mode>) {
        self.pointer_emulation.modes.hosts.insert(host.clone(), mode);
        self.sync_pointer_capability();
    }

    pub fn forget_host_pointer_emulation(&mut self, host: &ActivityId) {
        self.pointer_emulation.modes.hosts.remove(host);
        self.sync_pointer_capability();
    }

    /// Mode for a touch landing on `surface`, shown on `host`.
    pub fn pointer_emulation_for(&self, surface: &WlSurface, host: &ActivityId) -> Mode {
        self.pointer_emulation.modes.of(host, || {
            let client = surface.client()?;
            crate::launch::session_of(client.get_credentials(&self.display_handle).ok()?.pid)
        })
    }
}
