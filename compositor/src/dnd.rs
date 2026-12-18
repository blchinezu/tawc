//! Drag and drop between and within the windows of one host. Smithay's
//! `DnDGrab` talks to the apps; this starts it, ends it when Android takes
//! the input away, and keeps the picture that follows the pointer.
//! See notes/drag-and-drop.md.

use smithay::desktop::PopupPointerGrab;
use smithay::input::dnd::{DnDGrab, DndGrabHandler, DndTarget, GrabType, Source};
use smithay::input::pointer::{ClickGrab, Focus, MotionEvent, PointerHandle};
use smithay::input::touch::{TouchDownGrab, TouchHandle};
use smithay::input::Seat;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::{IsAlive, Logical, Point, Serial, SERIAL_COUNTER};
use smithay::wayland::compositor::{with_states, SurfaceAttributes};
use smithay::wayland::selection::data_device::WaylandDndGrabHandler;

use crate::compositor::TawcState;
use crate::host::ActivityId;

/// The drag a Wayland app has going. X11 apps draw their own picture, and
/// smithay starts their drags by itself.
pub struct Dnd {
    /// The host it started on.
    pub host: ActivityId,
    icon: Option<WlSurface>,
    /// The icon's top left corner from the pointer, in its own units.
    icon_offset: Point<i32, Logical>,
    /// The source window's placement scale, so the icon matches the item.
    scale: f64,
    /// The pointer or finger, in screen (host logical) coordinates.
    at: Point<f64, Logical>,
}

impl Dnd {
    /// The icon, where its top left corner goes on the screen, and its scale.
    pub fn icon(&self) -> Option<(&WlSurface, Point<f64, Logical>, f64)> {
        let icon = self.icon.as_ref().filter(|icon| icon.alive())?;
        Some((icon, self.at + self.icon_offset.to_f64().upscale(self.scale), self.scale))
    }
}

/// Now, on the clock of Android's input events.
fn now_ms() -> u32 {
    (crate::frame_stats::monotonic_ns() / 1_000_000) as u32
}

impl WaylandDndGrabHandler for TawcState {
    fn dnd_requested<S: Source>(
        &mut self,
        source: S,
        icon: Option<WlSurface>,
        seat: Seat<Self>,
        serial: Serial,
        type_: GrabType,
    ) {
        let dh = self.display_handle.clone();
        match type_ {
            GrabType::Pointer => {
                let pointer = seat.get_pointer();
                let Some((pointer, start)) = pointer.and_then(|p| p.grab_start_data().map(|s| (p, s))) else {
                    return source.cancel();
                };
                let window = self.pointer_frame.clone();
                let origin = start.focus.as_ref().map(|(focus, _)| focus.surface.clone());
                if !self.dnd_began(origin, icon, window, None) {
                    return source.cancel();
                }
                let grab = DnDGrab::new_pointer(&dh, start, source, seat);
                pointer.set_grab(self, grab, serial, Focus::Keep);
                // A pointer that rests from here on is over something too.
                if let Some(host) = self.dnd.as_ref().map(|dnd| dnd.host.clone()) {
                    crate::event_loop::pointer_motion_to(self, &host, self.pointer_screen_location, now_ms());
                }
            }
            GrabType::Touch => {
                let touch = seat.get_touch();
                let Some((touch, start)) = touch.and_then(|t| t.grab_start_data().map(|s| (t, s))) else {
                    return source.cancel();
                };
                let slot = i32::from(start.slot);
                let window = self.touch_frames.get(&slot).cloned();
                let origin = start.focus.as_ref().map(|(focus, _)| focus.surface.clone());
                if !self.dnd_began(origin, icon, window, Some(start.location)) {
                    return source.cancel();
                }
                // The app drags with the finger itself, so holding it
                // doesn't start another one.
                self.pointer_emulation.hold = None;
                crate::event_loop::clear_pointer_focus(self);
                let grab = DnDGrab::new_touch(&dh, start, source, seat);
                touch.set_grab(self, grab, serial);
                if let Some(at) = self.dnd.as_ref().map(|dnd| dnd.at) {
                    crate::event_loop::touch_motion(self, slot, at, now_ms());
                }
            }
        }
    }
}

impl DndGrabHandler for TawcState {
    fn dropped(&mut self, _: Option<DndTarget<'_, Self>>, _: bool, _: Seat<Self>, _: Point<f64, Logical>) {
        self.dnd_ended();
    }

    fn cancelled(&mut self, _: Seat<Self>, _: Point<f64, Logical>) {
        self.dnd_ended();
    }
}

impl TawcState {
    /// `at` is where it started in `window`'s frame, or `None` for wherever
    /// the pointer is. False when the window it starts in is gone.
    fn dnd_began(
        &mut self,
        origin: Option<WlSurface>,
        icon: Option<WlSurface>,
        window: Option<smithay::desktop::Window>,
        at: Option<Point<f64, Logical>>,
    ) -> bool {
        let Some(host) = origin.and_then(|origin| self.desktop.host_for_surface(&origin)) else {
            return false;
        };
        let placement = window
            .and_then(|window| self.window_placement(&window))
            .unwrap_or(crate::placement::Placement::IDENTITY);
        self.dnd = Some(Dnd {
            host,
            icon,
            icon_offset: Point::from((0, 0)),
            scale: placement.scale,
            at: at.map_or(self.pointer_screen_location, |at| placement.to_screen(at)),
        });
        self.needs_render = true;
        true
    }

    fn dnd_ended(&mut self) {
        self.dnd = None;
        self.needs_render = true;
    }

    pub fn dnd_moved(&mut self, screen: Point<f64, Logical>) {
        if let Some(dnd) = self.dnd.as_mut() {
            dnd.at = screen;
            self.needs_render = true;
        }
    }
}

/// An icon's commit can move it: apps attach the picture with the offset
/// that puts the grabbed point under the pointer.
pub fn committed(data: &mut TawcState, surface: &WlSurface) {
    let Some(dnd) = data.dnd.as_mut().filter(|dnd| dnd.icon.as_ref() == Some(surface)) else {
        return;
    };
    let moved = with_states(surface, |states| {
        states.cached_state.get::<SurfaceAttributes>().current().buffer_delta.take()
    });
    dnd.icon_offset += moved.unwrap_or_default();
}

/// Whether the pointer's grab is a drag. Both kinds, the X11 one has no
/// [`Dnd`].
fn pointer_drags(pointer: &PointerHandle<TawcState>) -> bool {
    pointer
        .with_grab(|_, grab| !grab.is::<ClickGrab<TawcState>>() && !grab.is::<PopupPointerGrab<TawcState>>())
        .unwrap_or(false)
}

/// Same for touch.
pub fn touch_drags(touch: &TouchHandle<TawcState>) -> bool {
    touch.with_grab(|_, grab| !grab.is::<TouchDownGrab<TawcState>>()).unwrap_or(false)
}

/// End a drag without a drop: Android took the pointer or the finger away.
/// The button's or the finger's release follows.
pub fn cancel(data: &mut TawcState, time: u32) {
    let pointer = data.seat.get_pointer().filter(pointer_drags);
    let touch = data.seat.get_touch().filter(touch_drags);
    if pointer.is_none() && touch.is_none() {
        return;
    }
    if data.dnd.is_none() {
        // An X11 app drags by itself and drops on the release, unless it saw
        // Escape.
        crate::event_loop::send_keyboard_key_press(data, crate::keymap::EVDEV_KEY_ESC);
        return;
    }
    if let Some(pointer) = pointer {
        let serial = SERIAL_COUNTER.next_serial();
        // Off every window first, or the release reaches one that never saw
        // the press.
        pointer.motion(data, None, &MotionEvent { location: data.pointer_location, serial, time });
        pointer.unset_grab(data, serial, time);
    }
    if let Some(touch) = touch {
        touch.cancel(data);
    }
}
