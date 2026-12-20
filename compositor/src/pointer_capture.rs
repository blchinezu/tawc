//! Pointer constraints (`zwp_pointer_constraints_v1`) and relative motion
//! (`zwp_relative_pointer_v1`).
//!
//! A pointer *lock* is what games use for mouse-look (SDL's relative mouse
//! mode, Xwayland's pointer warp emulation). The surface's Activity takes
//! Android pointer capture (`View.requestPointerCapture`): Android hides its
//! cursor and reports raw relative motion, which goes out as
//! `zwp_relative_pointer_v1.relative_motion` with no absolute motion. The
//! lock is active exactly while Android grants the capture, so the user
//! always gets the mouse back: Ctrl+Alt or leaving the window ends the
//! capture and the client sees `unlocked`; a click in the window or coming
//! back to it captures again for a persistent lock.
//!
//! A *confinement* is activated without capture: TAWC windows fill their
//! Activity, so the pointer can't leave them anyway, and Android keeps
//! drawing the cursor (a captured mouse has none).
//!
//! Based on zizka2022's confine-through-capture work in their fork.

use log::info;
use smithay::input::pointer::{PointerHandle, RelativeMotionEvent};
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::{Logical, Point};
use smithay::wayland::pointer_constraints::{
    with_pointer_constraint, PointerConstraint, PointerConstraintsHandler,
};

use crate::compositor::TawcState;
use crate::host::ActivityId;

/// The locked surface and the Activity capturing the mouse for it.
#[derive(Default)]
pub struct CaptureState {
    lock: Option<(WlSurface, ActivityId)>,
}

impl PointerConstraintsHandler for TawcState {
    fn new_constraint(&mut self, surface: &WlSurface, pointer: &PointerHandle<Self>) {
        let locked = with_pointer_constraint(surface, pointer, |constraint| {
            let Some(constraint) = constraint else {
                return false;
            };
            match &*constraint {
                PointerConstraint::Confined(_) => {
                    constraint.activate();
                    false
                }
                PointerConstraint::Locked(_) => true,
            }
        });
        if !locked {
            return;
        }
        let Some(activity_id) = crate::event_loop::host_for_surface(self, surface) else {
            return;
        };
        if let Some((old, old_activity)) = self.pointer_capture.lock.take() {
            deactivate(self, &old);
            crate::set_pointer_capture_from_native(&old_activity, false);
        }
        info!("pointer lock wanted on {}", activity_id);
        // Activated once Android grants the capture (`capture_changed`).
        crate::set_pointer_capture_from_native(&activity_id, true);
        self.pointer_capture.lock = Some((surface.clone(), activity_id));
    }

    fn remove_constraint(&mut self, surface: &WlSurface, _pointer: &PointerHandle<Self>) {
        if !matches!(&self.pointer_capture.lock, Some((s, _)) if s == surface) {
            return;
        }
        if let Some((_, activity_id)) = self.pointer_capture.lock.take() {
            info!("pointer lock off on {}", activity_id);
            crate::set_pointer_capture_from_native(&activity_id, false);
        }
    }

    fn cursor_position_hint(
        &mut self,
        _surface: &WlSurface,
        _pointer: &PointerHandle<Self>,
        _location: Point<f64, Logical>,
    ) {
    }
}

/// Android granted or ended the pointer capture of `activity_id`.
pub(crate) fn capture_changed(data: &mut TawcState, activity_id: &ActivityId, captured: bool, time: u32) {
    let Some((surface, _)) = data
        .pointer_capture
        .lock
        .clone()
        .filter(|(_, a)| a == activity_id)
    else {
        return;
    };
    let Some(pointer) = data.seat.get_pointer() else {
        return;
    };
    if captured {
        // Relative motion goes to the pointer focus: put it on the window
        // under the pointer, which lost it if the Activity lost focus.
        let focused = data.pointer_focus.as_ref().is_some_and(|(focus, _)| focus.surface == surface);
        if !focused {
            let at = data.pointer_screen_location;
            crate::event_loop::pointer_motion_to(data, activity_id, at, time);
        }
        let exists = with_pointer_constraint(&surface, &pointer, |constraint| {
            constraint.map(|constraint| constraint.activate()).is_some()
        });
        if !exists {
            data.pointer_capture.lock = None;
            crate::set_pointer_capture_from_native(activity_id, false);
        }
    } else {
        deactivate(data, &surface);
        // A oneshot lock is gone once deactivated: stop asking for capture.
        let exists = with_pointer_constraint(&surface, &pointer, |constraint| constraint.is_some());
        if !exists {
            data.pointer_capture.lock = None;
            crate::set_pointer_capture_from_native(activity_id, false);
        }
    }
}

/// Raw motion of a captured mouse: relative events for the pointer focus.
pub(crate) fn relative_motion(data: &mut TawcState, dx: f64, dy: f64, time: u32) {
    let Some(pointer) = data.seat.get_pointer() else {
        return;
    };
    let focus = data.pointer_focus.clone();
    let delta: Point<f64, Logical> = (dx, dy).into();
    pointer.relative_motion(
        data,
        focus,
        &RelativeMotionEvent { delta, delta_unaccel: delta, utime: time as u64 * 1000 },
    );
    pointer.frame(data);
}

fn deactivate(data: &mut TawcState, surface: &WlSurface) {
    let Some(pointer) = data.seat.get_pointer() else {
        return;
    };
    with_pointer_constraint(surface, &pointer, |constraint| {
        if let Some(constraint) = constraint {
            constraint.deactivate();
        }
    });
}
