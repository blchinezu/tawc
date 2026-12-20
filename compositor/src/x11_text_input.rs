//! Text input for X11 programs (notes/text-input.md "X11 programs").
//!
//! An X11 window's wl_surface belongs to Xwayland, which has no text
//! input, so text fields in X11 programs never got the on-screen
//! keyboard. TAWC's GTK 3 input-method module (`imtawc/`) runs inside
//! such a program, connects to the compositor as its own Wayland client
//! and names a stand-in surface through `tawc_x11_text_input_v1`. While
//! an X11 window of the module's process (by `_NET_WM_PID`) has keyboard
//! focus, text-input focus goes to that stand-in: the module's
//! `zwp_text_input_v3` gets enter/leave there and everything else in
//! text_input.rs works as for a Wayland client. Keys still go to the
//! window through Xwayland. Programs that talk IBus instead (Qt) get the
//! same through the app's IBus service: [`target_for`] names their
//! process's IBus contexts.

use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::{
    Client, DataInit, Dispatch, DisplayHandle, GlobalDispatch, New, Resource,
};

use crate::compositor::TawcState;
use crate::text_input::Target;
use crate::protocol::tawc_x11_text_input::server::tawc_x11_text_input_v1::{
    self, TawcX11TextInputV1,
};

/// A module's stand-in surface and the process it speaks for.
pub struct StandIn {
    pid: u32,
    surface: WlSurface,
}

impl GlobalDispatch<TawcX11TextInputV1, ()> for TawcState {
    fn bind(
        _state: &mut Self,
        _handle: &DisplayHandle,
        _client: &Client,
        resource: New<TawcX11TextInputV1>,
        _global_data: &(),
        data_init: &mut DataInit<'_, Self>,
    ) {
        data_init.init(resource, ());
    }
}

impl Dispatch<TawcX11TextInputV1, ()> for TawcState {
    fn request(
        state: &mut Self,
        client: &Client,
        _resource: &TawcX11TextInputV1,
        request: tawc_x11_text_input_v1::Request,
        _data: &(),
        dhandle: &DisplayHandle,
        _data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            tawc_x11_text_input_v1::Request::SetSurface { surface } => {
                let Some(pid) = client
                    .get_credentials(dhandle)
                    .ok()
                    .and_then(|c| u32::try_from(c.pid).ok())
                else {
                    return;
                };
                state.x11_stand_ins.retain(|s| s.pid != pid && s.surface.is_alive());
                state.x11_stand_ins.push(StandIn { pid, surface });
                refresh(state);
            }
            tawc_x11_text_input_v1::Request::Destroy => {}
        }
    }
}

/// What text-input focus names while `focus` has keyboard focus: the
/// stand-in of the X11 window's process; else that process's IBus
/// contexts (notes/text-input.md "IBus"), also for a Wayland client that
/// has no Wayland text input (Qt 5 here); else `focus` itself. The process
/// is `_NET_WM_PID` for an X11 window and the client's credentials for a
/// Wayland one.
pub fn target_for(state: &TawcState, focus: &WlSurface) -> Target {
    let x11_pid = state
        .x11_surfaces
        .iter()
        .find(|x11| x11.wl_surface().as_ref() == Some(focus))
        .map(|x11| x11.pid());
    let pid = match x11_pid {
        Some(pid) => {
            if let Some(stand_in) = pid.and_then(|pid| {
                state
                    .x11_stand_ins
                    .iter()
                    .find(|s| s.pid == pid && s.surface.is_alive())
            }) {
                return Target::Surface(stand_in.surface.clone());
            }
            pid
        }
        None if state.text_input_state.has_wayland_instance(focus) => None,
        None => focus
            .client()
            .and_then(|c| c.get_credentials(&state.display_handle).ok())
            .and_then(|c| u32::try_from(c.pid).ok()),
    };
    match pid {
        Some(pid) if state.text_input_state.has_ibus(pid) => Target::Ibus { pid, window: focus.clone() },
        _ => Target::Surface(focus.clone()),
    }
}

/// Drops stand-ins whose surface is gone and moves text-input focus when
/// its target changed under the same keyboard focus: a module or IBus
/// client that connected after its window got focus, or one that went away.
pub fn refresh(state: &mut TawcState) {
    state.x11_stand_ins.retain(|s| s.surface.is_alive());
    let Some(focus) = state.text_input_state.focused_surface.clone() else {
        return;
    };
    let target = target_for(state, &focus);
    let activity = state.desktop.host_for_surface(&focus);
    if state.text_input_state.target() != Some(&target) {
        state
            .text_input_state
            .update_focus(Some(&focus), Some(&target), activity.as_ref());
    }
    let Some(activity) = activity else {
        return;
    };
    if let Some(wanted) = keyboard_button_wanted(state, &focus, &target) {
        if state.text_input_state.keyboard_button.get(&activity) != Some(&wanted) {
            state.text_input_state.keyboard_button.insert(activity.clone(), wanted);
            crate::keyboard_button_from_native(&activity, wanted);
        }
    }
}

/// Whether the floating keyboard button belongs over `focus`'s window
/// (notes/text-input.md "Keyboard button"), or None while undecided. Yes
/// for a process that talks IBus: Qt keeps password fields from IBus. Yes
/// for an X11 window whose process reaches us through neither IBus nor
/// the GTK module, once it has had focus for 2 s: the module connects
/// only when GTK first needs it. No for everything else, where text input
/// covers the fields.
fn keyboard_button_wanted(state: &TawcState, focus: &WlSurface, target: &Target) -> Option<bool> {
    match target {
        Target::Ibus { .. } => Some(true),
        Target::Surface(s) if s == focus && state.x11_surfaces.iter().any(|x| x.wl_surface().as_ref() == Some(focus)) => {
            let since = state.text_input_state.focus_since?;
            (since.elapsed() >= std::time::Duration::from_secs(2)).then_some(true)
        }
        Target::Surface(_) => Some(false),
    }
}
