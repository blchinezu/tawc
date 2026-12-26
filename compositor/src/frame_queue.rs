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
//! (hidden host, covered) has no recent draw and its commits pass. So do
//! those of a synchronized subsurface: they apply with its parent's.
//!
//! An app frame that came late once leaves the queue one deeper than it
//! needs to be, and each frame after it a refresh later on screen. While
//! something moves steadily and the waiting frame is always ready long
//! before it is needed, one frame is skipped to get that back
//! ([`shorten`], `pacing::Surplus`).

use std::collections::{HashMap, VecDeque};

use smithay::backend::renderer::element::Id;
use smithay::backend::renderer::utils::CommitCounter;
use smithay::reexports::wayland_server::backend::ObjectId;
use smithay::reexports::wayland_server::protocol::{wl_buffer::WlBuffer, wl_surface::WlSurface};
use smithay::reexports::wayland_server::{Client, Resource};
use smithay::wayland::compositor::{add_blocker, is_sync_subsurface, Barrier, CompositorHandler};

use crate::compositor::TawcState;
use crate::pacing::Surplus;

/// A surface not drawn for this many refreshes isn't on screen.
const STALE_REFRESHES: i64 = 4;
/// An entry unused this long is dropped (its surface is likely gone).
const FORGET_NS: i64 = 10_000_000_000;

/// A held frame.
struct Waiting {
    frame: u64,
    client: Client,
    barrier: Barrier,
    buffer: ObjectId,
    /// Since when the client's GPU is done with it, as far as TAWC knows.
    ready_ns: Option<i64>,
}

#[derive(Default)]
struct Entry {
    /// Buffer commits let through and not drawn yet, and the last one's
    /// buffer.
    in_flight: u32,
    newest: Option<ObjectId>,
    last_commit: Option<CommitCounter>,
    last_draw_ns: i64,
    /// The refresh that last showed a new frame.
    last_new_ns: i64,
    last_seen_ns: i64,
    waiting: VecDeque<Waiting>,
    surplus: Surplus,
}

/// Names a frame for [`FrameQueue::ready`].
#[derive(Clone)]
pub struct Frame {
    surface: Id,
    number: u64,
}

#[derive(Default)]
pub struct FrameQueue {
    surfaces: HashMap<Id, Entry>,
    /// Let go; their commits apply in [`release`].
    released: Vec<(Client, Barrier)>,
    frames: u64,
}

impl FrameQueue {
    /// An android_wlegl surface as just drawn, or found unchanged on
    /// screen, and the commit and buffer it shows. `refresh` is the
    /// current one's vsync and the time between two.
    pub fn drawn(&mut self, id: &Id, commit: CommitCounter, buffer: &WlBuffer, now_ns: i64, refresh: (i64, i64)) {
        let Some(entry) = self.surfaces.get_mut(id) else { return };
        // A frame without damage doesn't move the counter.
        let new = if entry.newest.as_ref() == Some(&buffer.id()) {
            entry.in_flight
        } else {
            let counted = entry.last_commit.map(|last| commit.distance(Some(last)).unwrap_or(1) as u32);
            counted.unwrap_or(entry.in_flight).min(entry.in_flight)
        };
        if new > 0 {
            let (vsync_ns, period_ns) = refresh;
            if entry.last_new_ns > 0 {
                entry.surplus.shown((vsync_ns - entry.last_new_ns + period_ns / 2) / period_ns.max(1));
            }
            entry.last_new_ns = vsync_ns;
        }
        entry.last_commit = Some(commit);
        entry.last_draw_ns = now_ns;
        entry.last_seen_ns = now_ns;
        entry.in_flight -= new;
        if entry.in_flight == 0 {
            if let Some(next) = entry.waiting.pop_front() {
                self.released.push(entry.let_through(next));
            }
        }
    }

    /// The client's GPU has finished `frame`.
    pub fn ready(&mut self, frame: &Frame, now_ns: i64) {
        let waiting = self.surfaces.get_mut(&frame.surface).map(|e| &mut e.waiting);
        if let Some(held) = waiting.and_then(|w| w.iter_mut().find(|held| held.frame == frame.number)) {
            held.ready_ns.get_or_insert(now_ns);
        }
    }

    /// Whether `frame`'s surface is being drawn: something moves there.
    pub fn on_screen(&self, frame: &Frame, now_ns: i64, period_ns: i64) -> bool {
        let entry = self.surfaces.get(&frame.surface);
        entry.is_some_and(|e| now_ns - e.last_draw_ns < STALE_REFRESHES * period_ns)
    }

    /// Frames are held: a refresh has to come to let them go.
    pub fn holds(&self) -> bool {
        !self.released.is_empty() || self.surfaces.values().any(|e| !e.waiting.is_empty())
    }
}

impl Entry {
    fn let_through(&mut self, held: Waiting) -> (Client, Barrier) {
        self.in_flight += 1;
        self.newest = Some(held.buffer);
        (held.client, held.barrier)
    }

    fn let_all_through(&mut self) -> Vec<(Client, Barrier)> {
        let waiting = std::mem::take(&mut self.waiting);
        waiting.into_iter().map(|held| self.let_through(held)).collect()
    }
}

/// Pre-commit, for a commit that brings a new android_wlegl buffer: hold
/// it when the surface's previous frame is still to be drawn.
pub fn arrived(state: &mut TawcState, surface: &WlSurface, buffer: &WlBuffer) -> Frame {
    let now_ns = crate::frame_stats::monotonic_ns();
    let stale_ns = STALE_REFRESHES * state.output_refresh_period().as_nanos() as i64;
    let queue = &mut state.frame_queue;
    queue.frames += 1;
    let frame = Frame { surface: Id::from_wayland_resource(surface), number: queue.frames };
    if !queue.surfaces.contains_key(&frame.surface) {
        queue.surfaces.retain(|_, e| !e.waiting.is_empty() || now_ns - e.last_seen_ns < FORGET_NS);
    }
    let entry = queue.surfaces.entry(frame.surface.clone()).or_default();
    let on_screen = now_ns - entry.last_draw_ns < stale_ns;
    entry.last_seen_ns = now_ns;
    let sync = is_sync_subsurface(surface);
    if entry.in_flight > 0 && on_screen && !sync {
        if let Some(client) = surface.client() {
            let barrier = Barrier::new(false);
            add_blocker(surface, barrier.clone());
            entry.waiting.push_back(Waiting {
                frame: frame.number,
                client,
                barrier,
                buffer: buffer.id(),
                ready_ns: None,
            });
            state.frame_stats.queued();
            return frame;
        }
    }
    // Not drawn lately: nothing may stay held behind this one.
    let leftover = entry.let_all_through();
    entry.in_flight = if sync { 0 } else { 1 };
    entry.newest = Some(buffer.id());
    queue.released.extend(leftover);
    frame
}

/// Before a draw while something moves steadily: where the next frame has
/// always been ready long ahead, show it now instead of the one before it.
pub fn shorten(state: &mut TawcState, now_ns: i64) {
    let stale_ns = STALE_REFRESHES * state.output_refresh_period().as_nanos() as i64;
    let queue = &mut state.frame_queue;
    for entry in queue.surfaces.values_mut() {
        if now_ns - entry.last_draw_ns >= stale_ns {
            continue;
        }
        let next = entry.waiting.front().and_then(|held| held.ready_ns);
        if entry.surplus.drop_one(now_ns, next) {
            if let Some(held) = entry.waiting.pop_front() {
                queue.released.push(entry.let_through(held));
                state.frame_stats.shortened();
            }
        }
    }
    release(state);
}

/// After a draw: let the next frame of each drawn surface apply. It is
/// drawn at the next tick.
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

/// Each refresh: frames held for a surface that stopped being drawn go
/// through. `all` when nothing is drawn at all.
pub fn expire(state: &mut TawcState, all: bool) {
    let now_ns = crate::frame_stats::monotonic_ns();
    let stale_ns = STALE_REFRESHES * state.output_refresh_period().as_nanos() as i64;
    let queue = &mut state.frame_queue;
    for entry in queue.surfaces.values_mut() {
        if !entry.waiting.is_empty() && (all || now_ns - entry.last_draw_ns >= stale_ns) {
            queue.released.extend(entry.let_all_through());
        }
    }
    release(state);
}
