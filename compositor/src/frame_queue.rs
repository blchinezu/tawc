//! One new app frame per refresh. A frame that arrives while the frame
//! before it has not been drawn yet waits for the next refresh instead of
//! replacing it, like Android's BufferQueue: the app drew both, so both
//! are shown, one refresh apart. Without this the earlier frame is never
//! seen and the screen repeats a picture instead.
//!
//! A frame "in flight" is an android_wlegl buffer commit that was let
//! through and has not been drawn. While a surface has one, its later
//! buffer commits are held with a commit blocker and released one per
//! drawn refresh. Only surfaces being drawn queue: one that isn't
//! (hidden host, covered) has no recent draw and its commits pass.
//!
//! `touch /usr/share/tawc/frame-queue.off` turns it off (polled with the
//! frame counters' control files), for comparisons.

use std::collections::{HashMap, VecDeque};

use smithay::backend::renderer::element::Id;
use smithay::backend::renderer::utils::CommitCounter;
use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::reexports::wayland_server::{Client, Resource};
use smithay::wayland::compositor::{add_blocker, Barrier, CompositorHandler};

use crate::compositor::TawcState;

pub const OFF_FILE: &str = "frame-queue.off";

/// A surface not drawn for this many refreshes isn't on screen.
const STALE_REFRESHES: i64 = 4;
/// An entry unused this long is dropped (its surface is likely gone).
const FORGET_NS: i64 = 10_000_000_000;

#[derive(Default)]
struct Entry {
    /// Buffer commits let through and not drawn yet.
    in_flight: u32,
    last_commit: Option<CommitCounter>,
    last_draw_ns: i64,
    last_seen_ns: i64,
    waiting: VecDeque<(Client, Barrier)>,
}

pub struct FrameQueue {
    pub enabled: bool,
    surfaces: HashMap<Id, Entry>,
    /// Released by a draw; their commits apply after the tick's render.
    released: Vec<(Client, Barrier)>,
}

impl Default for FrameQueue {
    fn default() -> Self {
        Self { enabled: true, surfaces: HashMap::new(), released: Vec::new() }
    }
}

impl FrameQueue {
    /// A drawn android_wlegl surface and the commit it showed.
    pub fn drawn(&mut self, id: &Id, commit: CommitCounter, now_ns: i64) {
        let Some(entry) = self.surfaces.get_mut(id) else { return };
        let new = match entry.last_commit {
            Some(last) => commit.distance(Some(last)).unwrap_or(1) as u32,
            None => entry.in_flight,
        };
        entry.last_commit = Some(commit);
        entry.last_draw_ns = now_ns;
        entry.last_seen_ns = now_ns;
        entry.in_flight = entry.in_flight.saturating_sub(new);
        if entry.in_flight == 0 {
            if let Some(next) = entry.waiting.pop_front() {
                entry.in_flight = 1;
                self.released.push(next);
            }
        }
    }
}

/// Pre-commit, for a commit that brings a new android_wlegl buffer: hold
/// it when the surface's previous frame is still to be drawn.
pub fn arrived(state: &mut TawcState, surface: &WlSurface) {
    let now_ns = crate::frame_stats::monotonic_ns();
    let stale_ns = STALE_REFRESHES * state.output_refresh_period().as_nanos() as i64;
    let enabled = state.frame_queue.enabled;
    let entry = state.frame_queue.surfaces.entry(Id::from_wayland_resource(surface)).or_default();
    let on_screen = now_ns - entry.last_draw_ns < stale_ns;
    entry.last_seen_ns = now_ns;
    if enabled && entry.in_flight > 0 && on_screen {
        if let Some(client) = surface.client() {
            let barrier = Barrier::new(false);
            add_blocker(surface, barrier.clone());
            entry.waiting.push_back((client, barrier));
            state.frame_stats.queued();
            return;
        }
    }
    // Not drawn lately (or off): nothing may stay held behind this one.
    let leftover: Vec<_> = entry.waiting.drain(..).collect();
    entry.in_flight = 1;
    state.frame_queue.released.extend(leftover);
}

/// After the tick's render: let the next frame of each drawn surface
/// apply. It is drawn at the next tick.
pub fn release(state: &mut TawcState) {
    if state.frame_queue.released.is_empty() {
        return;
    }
    let dh = state.display_handle.clone();
    for (client, barrier) in std::mem::take(&mut state.frame_queue.released) {
        barrier.signal();
        state.client_compositor_state(&client).blocker_cleared(state, &dh);
    }
}

/// Housekeeping: frames held for a surface that stopped being drawn go
/// through, surfaces long gone are forgotten, and the off switch is read.
pub fn expire(state: &mut TawcState) {
    let now_ns = crate::frame_stats::monotonic_ns();
    let stale_ns = STALE_REFRESHES * state.output_refresh_period().as_nanos() as i64;
    let enabled = !std::path::Path::new(&crate::app_paths::get().share_dir).join(OFF_FILE).exists();
    let queue = &mut state.frame_queue;
    if enabled != queue.enabled {
        log::info!("frame queue: {}", if enabled { "on" } else { "off" });
        queue.enabled = enabled;
    }
    for entry in queue.surfaces.values_mut() {
        if !entry.waiting.is_empty() && (!enabled || now_ns - entry.last_draw_ns >= stale_ns) {
            queue.released.extend(entry.waiting.drain(..));
        }
    }
    queue.surfaces.retain(|_, e| !e.waiting.is_empty() || now_ns - e.last_seen_ns < FORGET_NS);
    release(state);
}
