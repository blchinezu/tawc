//! A frame callback for a client that is behind. Callbacks go out once
//! per refresh. A client whose frame takes longer than one refresh then
//! sits idle from its commit to the next refresh before it may start the
//! following frame: it settles on every second refresh, looks half idle
//! to Android's CPU governor, and so stays slow. When a window's commit
//! asks for a callback more than one refresh after its last one went out,
//! the callback is sent at once instead.
//!
//! A client that keeps up is not affected: its commit arrives within the
//! refresh, and it stays locked to the tick. A client that was idle is
//! not either, or its first frame would be answered early and every later
//! one would sit a refresh longer in the frame queue.
//!
//! `touch /usr/share/tawc/late-callback.off` turns it off (polled with
//! the frame counters' control files), for comparisons.

use std::collections::HashMap;
use std::time::Duration;

use smithay::reexports::wayland_server::backend::ObjectId;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::Resource;
use smithay::wayland::compositor::{with_states, SurfaceAttributes};

use crate::compositor::TawcState;

pub const OFF_FILE: &str = "late-callback.off";

/// A client silent for this many refreshes was idle, not behind.
const IDLE_REFRESHES: i64 = 6;
/// An entry unused this long is dropped (its surface is likely gone).
const FORGET_NS: i64 = 10_000_000_000;

pub struct LateCallbacks {
    pub enabled: bool,
    /// When each window's root surface last had a frame callback sent.
    last_sent_ns: HashMap<ObjectId, i64>,
}

impl Default for LateCallbacks {
    fn default() -> Self {
        Self { enabled: true, last_sent_ns: HashMap::new() }
    }
}

fn wants_callback(surface: &WlSurface) -> bool {
    with_states(surface, |states| {
        !states.cached_state.get::<SurfaceAttributes>().current().frame_callbacks.is_empty()
    })
}

/// Before the tick's callbacks go out: note the windows that get one.
/// `time_ns` is the refresh they are sent for.
pub fn before_tick(state: &mut TawcState, time_ns: i64) {
    if !state.late_callbacks.enabled {
        return;
    }
    let roots: Vec<ObjectId> = state
        .desktop
        .shown_host_ids(&state.hosts)
        .iter()
        .filter(|host| state.desktop.host_on_screen(&state.hosts, host))
        // Those are meant to be slow.
        .filter(|host| !state.frame_limits.contains_key(*host))
        .flat_map(|host| state.desktop.roots_for_host(host))
        .filter(|root| wants_callback(root))
        .map(|root| root.id())
        .collect();
    for id in roots {
        state.late_callbacks.last_sent_ns.insert(id, time_ns);
    }
}

/// A commit was applied. If it is a shown window's and the refresh after
/// its last callback has passed, answer its frame request now.
pub fn committed(state: &mut TawcState, surface: &WlSurface) {
    if !state.late_callbacks.enabled {
        return;
    }
    let Some(window) = state.desktop.window(surface).cloned() else { return };
    let Some(&last_ns) = state.late_callbacks.last_sent_ns.get(&surface.id()) else { return };
    let now_ns = crate::frame_stats::monotonic_ns();
    let period = state.output_refresh_period().as_nanos() as i64;
    let since = now_ns - last_ns;
    if since <= period || since >= IDLE_REFRESHES * period || !wants_callback(surface) {
        return;
    }
    let shown = state
        .desktop
        .host_for_surface(surface)
        .is_some_and(|host| state.desktop.host_on_screen(&state.hosts, &host));
    if !shown {
        return;
    }
    state.late_callbacks.last_sent_ns.insert(surface.id(), now_ns);
    state.frame_stats.late_callback();
    let output = state.output.clone();
    window.send_frame(&output, Duration::from_nanos(now_ns.max(0) as u64), None, |_, _| {
        Some(output.clone())
    });
}

/// Housekeeping: forget surfaces long gone and read the off switch.
pub fn expire(state: &mut TawcState) {
    let now_ns = crate::frame_stats::monotonic_ns();
    let enabled = !std::path::Path::new(&crate::app_paths::get().share_dir).join(OFF_FILE).exists();
    let late = &mut state.late_callbacks;
    if enabled != late.enabled {
        log::info!("late frame callbacks: {}", if enabled { "on" } else { "off" });
        late.enabled = enabled;
    }
    late.last_sent_ns.retain(|_, sent| now_ns - *sent < FORGET_NS);
}
