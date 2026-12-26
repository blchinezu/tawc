//! Windows whose program keeps the screen on (`zwp_idle_inhibit_v1`): a
//! browser or player while a video plays (notes/launcher.md "Keep screen
//! on"). Android is told per host and holds the screen only while that
//! window is on it.

use std::collections::HashSet;

use smithay::reexports::wayland_server::Resource;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::wayland::idle_inhibit::IdleInhibitHandler;

use crate::compositor::TawcState;
use crate::host::ActivityId;

#[derive(Default)]
pub struct KeepOn {
    /// One entry per inhibitor; a surface can have several.
    surfaces: Vec<WlSurface>,
    /// What Android knows.
    hosts: HashSet<ActivityId>,
}

impl IdleInhibitHandler for TawcState {
    fn inhibit(&mut self, surface: WlSurface) {
        self.keep_on.surfaces.push(surface);
    }

    fn uninhibit(&mut self, surface: WlSurface) {
        if let Some(i) = self.keep_on.surfaces.iter().position(|s| *s == surface) {
            self.keep_on.surfaces.swap_remove(i);
        }
    }
}

/// Tell Android what changed since the last dispatch.
pub fn refresh(data: &mut TawcState) {
    if data.keep_on.surfaces.is_empty() && data.keep_on.hosts.is_empty() {
        return;
    }
    // A program that ends doesn't take its inhibitors back.
    data.keep_on.surfaces.retain(|s| s.is_alive());
    let hosts: HashSet<ActivityId> =
        data.keep_on.surfaces.iter().filter_map(|s| data.desktop.host_for_surface(s)).collect();
    for host in hosts.symmetric_difference(&data.keep_on.hosts) {
        crate::keep_screen_on_from_native(host, hosts.contains(host));
    }
    data.keep_on.hosts = hosts;
}
