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

use std::collections::HashMap;
use std::time::Duration;

use smithay::reexports::wayland_server::backend::ObjectId;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::Resource;
use smithay::wayland::compositor::{get_parent, with_states, SurfaceAttributes};

use crate::compositor::TawcState;

/// A client silent for this many refreshes was idle, not behind.
const IDLE_REFRESHES: i64 = 6;
/// An entry unused this long is dropped (its surface is likely gone).
const FORGET_NS: i64 = 10_000_000_000;

#[derive(Default)]
pub struct LateCallbacks {
    /// When each window's root surface last had a frame callback sent.
    last_sent_ns: HashMap<ObjectId, i64>,
}

impl LateCallbacks {
    /// `window`'s last frame callback went out more than one refresh ago,
    /// and not so long ago that it was idle.
    fn behind(&self, window: &WlSurface, now_ns: i64, period_ns: i64) -> bool {
        self.last_sent_ns
            .get(&window.id())
            .is_some_and(|sent| (period_ns + 1..IDLE_REFRESHES * period_ns).contains(&(now_ns - sent)))
    }
}

/// Whether a commit to `surface` would be answered at once ([`committed`]),
/// so that it shouldn't wait for the next refresh.
pub fn is_behind(state: &TawcState, surface: &WlSurface) -> bool {
    let mut root = surface.clone();
    while let Some(parent) = get_parent(&root) {
        root = parent;
    }
    let period_ns = state.output_refresh_period().as_nanos() as i64;
    state.late_callbacks.behind(&root, crate::frame_stats::monotonic_ns(), period_ns)
}

fn wants_callback(surface: &WlSurface) -> bool {
    with_states(surface, |states| {
        !states.cached_state.get::<SurfaceAttributes>().current().frame_callbacks.is_empty()
    })
}

/// Before the tick's callbacks go out: note the windows that get one.
/// `time_ns` is the refresh they are sent for, or now if they had to wait
/// within it.
pub fn before_tick(state: &mut TawcState, time_ns: i64) {
    let (slow, shown): (Vec<_>, Vec<_>) = state
        .desktop
        .shown_host_ids(&state.hosts)
        .into_iter()
        .filter(|host| state.desktop.host_on_screen(&state.hosts, host))
        .partition(|host| {
            state.frame_limits.contains_key(host) || state.hosts.get(host).is_some_and(|host| host.tempo.calm())
        });
    let sent = &mut state.late_callbacks.last_sent_ns;
    // Those are meant to be slow.
    for root in slow.iter().flat_map(|host| state.desktop.roots_for_host(host)) {
        sent.remove(&root.id());
    }
    let roots: Vec<ObjectId> = shown
        .iter()
        .flat_map(|host| state.desktop.roots_for_host(host))
        .filter(|root| wants_callback(root))
        .map(|root| root.id())
        .collect();
    for id in roots {
        if sent.insert(id, time_ns).is_none() {
            // Not once per tick: only a new window makes the list longer.
            sent.retain(|_, sent| time_ns - *sent < FORGET_NS);
        }
    }
}

/// A commit was applied. If it is a shown window's and the refresh after
/// its last callback has passed, answer its frame request now.
pub fn committed(state: &mut TawcState, surface: &WlSurface) {
    let Some(window) = state.desktop.window(surface).cloned() else { return };
    let now_ns = crate::frame_stats::monotonic_ns();
    let period_ns = state.output_refresh_period().as_nanos() as i64;
    if !state.late_callbacks.behind(surface, now_ns, period_ns) || !wants_callback(surface) {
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
