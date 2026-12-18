//! What holds the seat's keyboard focus: a `wl_surface`, and the X11 window
//! behind it if there is one.
//!
//! Xwayland only gets `wl_keyboard.enter` for the surface; which X11 window
//! has the X input focus is the window manager's job. Without it toolkits
//! treat their window as inactive (no shortcuts). Smithay's `X11Surface`
//! target does both.

use std::borrow::Cow;

use smithay::backend::input::KeyState;
use smithay::desktop::PopupKind;
use smithay::input::keyboard::{KeyboardTarget, KeysymHandle, ModifiersState};
use smithay::input::Seat;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::{IsAlive, Serial};
use smithay::wayland::seat::WaylandFocus;
use smithay::xwayland::X11Surface;

use crate::compositor::TawcState;

#[derive(Clone, Debug, PartialEq)]
pub struct KeyboardFocus {
    pub surface: WlSurface,
    pub x11: Option<X11Surface>,
}

impl KeyboardFocus {
    fn target(&self) -> &dyn KeyboardTarget<TawcState> {
        match &self.x11 {
            Some(x11) => x11,
            None => &self.surface,
        }
    }
}

impl From<WlSurface> for KeyboardFocus {
    fn from(surface: WlSurface) -> Self {
        Self { surface, x11: None }
    }
}

impl From<PopupKind> for KeyboardFocus {
    fn from(popup: PopupKind) -> Self {
        WlSurface::from(popup).into()
    }
}

impl From<KeyboardFocus> for WlSurface {
    fn from(focus: KeyboardFocus) -> Self {
        focus.surface
    }
}

impl IsAlive for KeyboardFocus {
    fn alive(&self) -> bool {
        self.surface.alive()
    }
}

impl WaylandFocus for KeyboardFocus {
    fn wl_surface(&self) -> Option<Cow<'_, WlSurface>> {
        Some(Cow::Borrowed(&self.surface))
    }
}

impl KeyboardTarget<TawcState> for KeyboardFocus {
    fn enter(&self, seat: &Seat<TawcState>, data: &mut TawcState, keys: Vec<KeysymHandle<'_>>, serial: Serial) {
        self.target().enter(seat, data, keys, serial)
    }

    fn leave(&self, seat: &Seat<TawcState>, data: &mut TawcState, serial: Serial) {
        self.target().leave(seat, data, serial)
    }

    fn key(
        &self,
        seat: &Seat<TawcState>,
        data: &mut TawcState,
        key: KeysymHandle<'_>,
        state: KeyState,
        serial: Serial,
        time: u32,
    ) {
        self.target().key(seat, data, key, state, serial, time)
    }

    fn modifiers(&self, seat: &Seat<TawcState>, data: &mut TawcState, modifiers: ModifiersState, serial: Serial) {
        self.target().modifiers(seat, data, modifiers, serial)
    }
}
