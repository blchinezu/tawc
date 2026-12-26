//! Opt-in frame counters: how many refreshes TAWC draws, how many of
//! them carry a new app frame, and how many app frames are replaced
//! before any refresh shows them. A guest starts a measurement with
//! `touch /usr/share/tawc/frame-stats.start` (`frame-stats.whole` before it
//! to have every frame drawn whole, to compare) and ends it with
//! `touch /usr/share/tawc/frame-stats.stop`, which writes
//! `/usr/share/tawc/frame-stats.txt` (the share dir, watched with
//! inotify). Off, nothing is measured.

use std::collections::{HashMap, VecDeque};
use std::ffi::{c_void, CString};
use std::fmt::Write as _;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};

use smithay::backend::egl::ffi as egl_ffi;
use smithay::backend::renderer::element::Id;
use smithay::backend::renderer::utils::CommitCounter;
use smithay::reexports::calloop::generic::Generic;
use smithay::reexports::calloop::{Interest, LoopHandle, Mode, PostAction};

use crate::compositor::TawcState;

const START_FILE: &str = "frame-stats.start";
const STOP_FILE: &str = "frame-stats.stop";
const WHOLE_FILE: &str = "frame-stats.whole";
const REPORT_FILE: &str = "frame-stats.txt";
const MAX_SAMPLES: usize = 50_000;

// EGL_ANDROID_get_frame_timestamps.
const EGL_TIMESTAMPS_ANDROID: i32 = 0x3430;
const EGL_RENDERING_COMPLETE_TIME_ANDROID: i32 = 0x3435;
const EGL_DISPLAY_PRESENT_TIME_ANDROID: i32 = 0x343A;
const EGL_TIMESTAMP_PENDING_ANDROID: i64 = -2;

type FnGetNextFrameId = unsafe extern "C" fn(*const c_void, *const c_void, *mut u64) -> u32;
type FnGetFrameTimestamps =
    unsafe extern "C" fn(*const c_void, *const c_void, u64, i32, *const i32, *mut i64) -> u32;

#[derive(Clone, Copy)]
struct Timestamps {
    next_frame_id: FnGetNextFrameId,
    frame_timestamps: FnGetFrameTimestamps,
}

impl Timestamps {
    /// Smithay opens libEGL privately, so its own entry points are used
    /// rather than `dlsym(RTLD_DEFAULT)`, which can't see it.
    fn load(display: *const c_void) -> Result<Self, &'static str> {
        unsafe {
            let ext = egl_ffi::egl::QueryString(display as _, egl_ffi::egl::EXTENSIONS as i32);
            let listed = !ext.is_null()
                && std::ffi::CStr::from_ptr(ext)
                    .to_string_lossy()
                    .split(' ')
                    .any(|e| e == "EGL_ANDROID_get_frame_timestamps");
            if !listed {
                return Err("Android's EGL doesn't offer EGL_ANDROID_get_frame_timestamps");
            }
            let proc = |name: &str| {
                let c = CString::new(name).unwrap();
                egl_ffi::egl::GetProcAddress(c.as_ptr()) as *const c_void
            };
            let next = proc("eglGetNextFrameIdANDROID");
            let stamps = proc("eglGetFrameTimestampsANDROID");
            if next.is_null() || stamps.is_null() {
                return Err("its functions are missing");
            }
            Ok(Self {
                next_frame_id: std::mem::transmute::<*const c_void, FnGetNextFrameId>(next),
                frame_timestamps: std::mem::transmute::<*const c_void, FnGetFrameTimestamps>(stamps),
            })
        }
    }
}

/// Millisecond samples; percentiles at report time.
#[derive(Default)]
struct Samples(Vec<f32>);

impl Samples {
    fn add(&mut self, ns: i64) {
        if self.0.len() < MAX_SAMPLES {
            self.0.push(ns as f32 / 1e6);
        }
    }

    fn summary(&self) -> String {
        if self.0.is_empty() {
            return "none".into();
        }
        let mut v = self.0.clone();
        v.sort_by(|a, b| a.total_cmp(b));
        let at = |p: f32| v[((v.len() - 1) as f32 * p) as usize];
        format!("p50 {:.1} ms, p95 {:.1}, p99 {:.1}, max {:.1} ({} samples)", at(0.5), at(0.95), at(0.99), v[v.len() - 1], v.len())
    }
}

#[derive(Default)]
pub struct FrameStats {
    enabled: bool,
    /// Every frame is drawn whole while measuring.
    whole: bool,
    /// Frames drawn in part, and the shares of the screen that changed and
    /// that were drawn, summed over all frames.
    partial: u64,
    changed_share: f64,
    drawn_share: f64,
    /// Buffers drawn into by their age, 0 to 9 and more.
    ages: [u64; 10],
    started_ns: i64,
    period_ns: i64,
    size: (i32, i32),
    ticks: u64,
    renders: u64,
    /// Ticks that kept the frame on screen: nothing to draw differed.
    skipped: u64,
    /// Drawn refreshes that showed at least one new app frame.
    renders_new: u64,
    tick_new: bool,
    tick_vsync_ns: i64,
    tick_start_ns: i64,
    tick_start: Samples,
    render: Samples,
    tick_done: Samples,
    /// Display intervals between consecutive TAWC frames, in refreshes:
    /// [1, 2, 3+].
    present: [u64; 3],
    present_lost: u64,
    last_present_ns: i64,
    /// Swapped frames waiting for their display time: EGL surface, frame
    /// id, the tick's vsync, when it was swapped, and when the app frame it
    /// first showed arrived.
    pending: VecDeque<(usize, u64, i64, i64, Option<i64>)>,
    /// The start of the last swap, and the GPU done with its frame after that.
    swap_ns: i64,
    gpu_done: Samples,
    timestamps_enabled: Vec<usize>,
    timestamps: Option<Result<Timestamps, &'static str>>,
    /// Refreshes between an app surface's consecutive new frames on
    /// screen: [1, 2, 3+]. 1 is smooth; a pause longer than
    /// [`MAX_GAP`] refreshes is the app idling, not counted.
    app_cadence: [u64; 3],
    /// App frames replaced by a newer one before a TAWC frame showed them.
    app_unseen: u64,
    last_commit: HashMap<Id, (CommitCounter, i64)>,
    /// How long commits waited for their GPU fence, and how many didn't.
    held: Samples,
    not_held: u64,
    /// Held frames still on the GPU when a tick started: how long after
    /// the tick they were ready.
    late: Samples,
    /// App frames held for the refresh after their predecessor's.
    queued: u64,
    late_callbacks: u64,
    /// Fences found signaled when a refresh looked at them.
    at_refresh: u64,
    /// Draws put off within their refresh.
    late_draws: u64,
    /// App frames skipped to shorten a queue.
    shortened: u64,
    /// How long callbacks waited for the finger's move, and how often none
    /// came.
    touch_wait: Samples,
    touch_missed: u64,
    /// Finger moves that got out before their refresh's callbacks, and
    /// right after them.
    touch_moves: [u64; 2],
    /// Arrival times of each surface's frames not drawn yet, oldest first.
    arrivals: HashMap<Id, VecDeque<i64>>,
    tick_arrival: Option<i64>,
    /// App frame arrival (its commit) to the display showing it.
    app_latency: Samples,
    /// A TAWC frame's vsync to the display showing it.
    present_after_vsync: Samples,
    /// android_wlegl commits, time after the tick started.
    arrival: Samples,
    swap: Samples,
    /// Every picture drawn: when, and the share of the screen that is new
    /// in thousandths.
    pictures: Vec<(i64, u16)>,
    /// The display rates asked for in mHz, and those it had.
    asked: Vec<(i64, i32)>,
    given: Vec<(i64, i32)>,
}

/// Longest gap, in refreshes, that still counts as one animation.
const MAX_GAP: i64 = 6;

impl FrameStats {
    pub fn enabled(&self) -> bool {
        self.enabled
    }

    fn start(&mut self, now_ns: i64, period_ns: i64, whole: bool) {
        let timestamps = self.timestamps.take();
        *self = Self { enabled: true, whole, started_ns: now_ns, period_ns, timestamps, ..Default::default() };
    }

    /// Every frame is to be drawn whole, to compare.
    pub fn draws_whole(&self) -> bool {
        self.enabled && self.whole
    }

    pub fn buffer_age(&mut self, age: i32) {
        if self.enabled {
            self.ages[age.clamp(0, 9) as usize] += 1;
        }
    }

    /// `changed` of a screen of `size` differs, and `drawn` gets drawn.
    pub fn area(&mut self, changed: [i32; 4], drawn: [i32; 4], size: (i32, i32)) {
        if self.enabled {
            let all = (f64::from(size.0) * f64::from(size.1)).max(1.0);
            let share = |area: [i32; 4]| f64::from(area[2]) * f64::from(area[3]) / all;
            self.partial += u64::from(share(drawn) < 1.0);
            self.changed_share += share(changed);
            self.drawn_share += share(drawn);
        }
    }

    pub fn picture(&mut self, now_ns: i64, new_pixels: i64, all_pixels: i64) {
        if self.enabled && self.pictures.len() < MAX_SAMPLES {
            self.pictures.push((now_ns, (new_pixels * 1000 / all_pixels.max(1)).clamp(0, 1000) as u16));
        }
    }

    pub fn display_rate(&mut self, now_ns: i64, mhz: i32, given: bool) {
        if self.enabled {
            let list = if given { &mut self.given } else { &mut self.asked };
            if list.last().is_none_or(|(_, last)| *last != mhz) {
                list.push((now_ns, mhz));
            }
        }
    }

    /// A line for each second: pictures, how much of the screen is new in
    /// them, the gaps between them in ms, and the display rates asked for
    /// and had.
    fn seconds(&self, now_ns: i64) -> String {
        let mut s = String::from("second: pictures | new % of the screen x times | gaps in ms x times, display asked and had\n");
        let mut before = None;
        for second in 0..(now_ns - self.started_ns) / 1_000_000_000 {
            let from = self.started_ns + second * 1_000_000_000;
            let within = |ns: i64| (from..from + 1_000_000_000).contains(&ns);
            let mut shares: Vec<u16> = Vec::new();
            let mut gaps = std::collections::BTreeMap::<i64, u32>::new();
            for (ns, share) in self.pictures.iter().filter(|(ns, _)| within(*ns)) {
                shares.push(*share);
                if let Some(before) = before.replace(*ns) {
                    *gaps.entry((ns - before + 500_000) / 1_000_000).or_default() += 1;
                }
            }
            let _ = write!(s, "{second}: {} |", shares.len());
            let mut sizes = std::collections::BTreeMap::<u16, u32>::new();
            for share in shares {
                *sizes.entry(if share < 10 { 0 } else { (share + 5) / 10 }).or_default() += 1;
            }
            for (size, times) in sizes {
                let _ = write!(s, " {size}%x{times}");
            }
            s.push_str(" |");
            for (gap, times) in gaps {
                let _ = write!(s, " {gap}x{times}");
            }
            for (name, list) in [("asked", &self.asked), ("had", &self.given)] {
                for (ns, mhz) in list.iter().filter(|(ns, _)| within(*ns)) {
                    let _ = write!(s, " {name} {} at .{:03}", mhz / 1000, (ns - from) / 1_000_000);
                }
            }
            s.push('\n');
        }
        s
    }

    pub fn tick(&mut self, vsync_ns: i64, start_ns: i64) {
        if !self.enabled {
            return;
        }
        self.ticks += 1;
        self.tick_vsync_ns = vsync_ns;
        self.tick_start_ns = start_ns;
        self.tick_start.add(start_ns - vsync_ns);
    }

    pub fn rendered(&mut self, vsync_ns: i64, start_ns: i64, done_ns: i64) {
        if !self.enabled {
            return;
        }
        self.renders += 1;
        self.renders_new += std::mem::take(&mut self.tick_new) as u64;
        self.render.add(done_ns - start_ns);
        self.tick_done.add(done_ns - vsync_ns);
    }

    pub fn set_size(&mut self, w: i32, h: i32) {
        self.size = (w, h);
    }

    /// One drawn app surface: how many commits it had since the last draw.
    pub fn app_surface(&mut self, id: &Id, commit: CommitCounter) {
        if !self.enabled {
            return;
        }
        let vsync = self.tick_vsync_ns;
        let Some(&(last, last_vsync)) = self.last_commit.get(id) else {
            self.last_commit.insert(id.clone(), (commit, vsync));
            // The frame this first draw shows.
            if let Some(arrivals) = self.arrivals.get_mut(id) {
                arrivals.pop_front();
            }
            return;
        };
        let new = commit.distance(Some(last)).unwrap_or(1);
        if new == 0 {
            return;
        }
        self.tick_new = true;
        if let Some(arrivals) = self.arrivals.get_mut(id) {
            for _ in 0..new {
                self.tick_arrival = arrivals.pop_front().or(self.tick_arrival);
            }
        }
        self.app_unseen += new as u64 - 1;
        if self.period_ns > 0 && last_vsync > 0 {
            let gap = ((vsync - last_vsync) as f64 / self.period_ns as f64).round() as i64;
            if (1..=MAX_GAP).contains(&gap) {
                self.app_cadence[(gap - 1).min(2) as usize] += 1;
            }
        }
        self.last_commit.insert(id.clone(), (commit, vsync));
    }

    /// A held frame's fence signaled.
    pub fn fence_signaled(&mut self, held_since_ns: i64, now_ns: i64) {
        if !self.enabled {
            return;
        }
        self.held.add(now_ns - held_since_ns);
        if held_since_ns < self.tick_start_ns {
            self.late.add(now_ns - self.tick_start_ns);
        }
    }

    pub fn skipped(&mut self) {
        if self.enabled {
            self.skipped += 1;
        }
    }

    pub fn queued(&mut self) {
        if self.enabled {
            self.queued += 1;
        }
    }

    pub fn late_callback(&mut self) {
        if self.enabled {
            self.late_callbacks += 1;
        }
    }

    pub fn fence_at_refresh(&mut self) {
        if self.enabled {
            self.at_refresh += 1;
        }
    }

    pub fn late_draw(&mut self) {
        if self.enabled {
            self.late_draws += 1;
        }
    }

    pub fn shortened(&mut self) {
        if self.enabled {
            self.shortened += 1;
        }
    }

    pub fn touch_waited(&mut self, ns: i64, came: bool) {
        if self.enabled {
            self.touch_wait.add(ns);
            self.touch_missed += !came as u64;
        }
    }

    pub fn touch_move(&mut self, before_callbacks: bool) {
        if self.enabled {
            self.touch_moves[!before_callbacks as usize] += 1;
        }
    }

    pub fn fence_ready(&mut self) {
        if self.enabled {
            self.not_held += 1;
        }
    }

    pub fn app_commit(&mut self, id: Id, now_ns: i64) {
        if self.enabled {
            let arrivals = self.arrivals.entry(id).or_default();
            if arrivals.len() >= 16 {
                arrivals.pop_front();
            }
            arrivals.push_back(now_ns);
        }
        if self.enabled && self.tick_start_ns > 0 && now_ns - self.tick_start_ns < 4 * self.period_ns {
            self.arrival.add(now_ns - self.tick_start_ns);
        }
    }

    pub fn swapped(&mut self, ns: i64) {
        if self.enabled {
            self.swap.add(ns);
        }
    }

    /// Before `eglSwapBuffers`: the id of the frame about to be queued.
    pub fn before_swap(&mut self, display: *const c_void, surface: *const c_void) -> Option<u64> {
        if !self.enabled {
            return None;
        }
        let t = *self.timestamps.get_or_insert_with(|| Timestamps::load(display)).as_ref().ok()?;
        let key = surface as usize;
        if !self.timestamps_enabled.contains(&key) {
            let on = unsafe { egl_ffi::egl::SurfaceAttrib(display as _, surface as _, EGL_TIMESTAMPS_ANDROID, 1) };
            if on == 0 {
                self.timestamps = Some(Err("turning them on for TAWC's window failed"));
                return None;
            }
            self.timestamps_enabled.push(key);
        }
        self.swap_ns = monotonic_ns();
        let mut id = 0u64;
        (unsafe { (t.next_frame_id)(display, surface, &mut id) } != 0).then_some(id)
    }

    pub fn after_swap(&mut self, surface: *const c_void, frame: Option<u64>) {
        if let Some(id) = frame {
            self.pending.push_back((surface as usize, id, self.tick_vsync_ns, self.swap_ns, self.tick_arrival.take()));
        }
    }

    /// Collect display times that have arrived (a few frames later).
    pub fn poll_presents(&mut self, display: *const c_void) {
        if !self.enabled {
            return;
        }
        let Some(Ok(t)) = self.timestamps.as_ref() else { return };
        while let Some(&(surface, id, vsync, swapped, arrival)) = self.pending.front() {
            let what = [EGL_DISPLAY_PRESENT_TIME_ANDROID, EGL_RENDERING_COMPLETE_TIME_ANDROID];
            let mut value = [0i64; 2];
            let ok = unsafe {
                (t.frame_timestamps)(display, surface as *const c_void, id, 2, what.as_ptr(), value.as_mut_ptr())
            } != 0;
            if ok && value[0] == EGL_TIMESTAMP_PENDING_ANDROID {
                break;
            }
            self.pending.pop_front();
            if ok && value[1] > 0 {
                self.gpu_done.add((value[1] - swapped).max(0));
            }
            // Now and then Android gives a time hours ahead.
            if !ok || value[0] <= 0 || value[0] - vsync > 1_000_000_000 {
                self.present_lost += 1;
                continue;
            }
            if self.last_present_ns > 0 && self.period_ns > 0 {
                let refreshes = ((value[0] - self.last_present_ns) as f64 / self.period_ns as f64).round() as i64;
                self.present[(refreshes.max(1) - 1).min(2) as usize] += 1;
            }
            self.present_after_vsync.add(value[0] - vsync);
            if let Some(arrival) = arrival {
                self.app_latency.add(value[0] - arrival);
            }
            self.last_present_ns = value[0];
        }
        // Frames whose timestamps never come (surface gone) don't pile up.
        while self.pending.len() > 64 {
            self.pending.pop_front();
            self.present_lost += 1;
        }
    }

    fn report(&self, now_ns: i64) -> String {
        let mut s = String::new();
        let secs = (now_ns - self.started_ns) as f64 / 1e9;
        let hz = if self.period_ns > 0 { 1e9 / self.period_ns as f64 } else { 0.0 };
        let (w, h) = self.size;
        let _ = writeln!(s, "TAWC frame stats: {secs:.1} s, {hz:.0} Hz, {w}x{h}");
        let _ = writeln!(s, "vsync ticks {}, TAWC frames drawn {}, with a new app frame {}, skipped as unchanged {}", self.ticks, self.renders, self.renders_new, self.skipped);
        let _ = writeln!(s, "tick start after vsync: {}", self.tick_start.summary());
        let _ = writeln!(s, "draw + swap: {}", self.render.summary());
        let _ = writeln!(s, "  of which eglSwapBuffers: {}", self.swap.summary());
        let _ = writeln!(s, "vsync to swap done: {}", self.tick_done.summary());
        let _ = writeln!(s, "GPU done after the swap: {}", self.gpu_done.summary());
        let frames = self.renders.max(1);
        let average = |share: f64| 100.0 * share / frames as f64;
        let _ = writeln!(s, "of the screen changed {:.1}%, was drawn {:.1}% (averages); frames drawn in part: {}", average(self.changed_share), average(self.drawn_share), self.partial);
        let _ = writeln!(s, "buffers by age in frames, 0 to 9+: {:?}", self.ages);
        match self.timestamps {
            Some(Ok(_)) => {
                let [one, two, more] = self.present;
                let _ = writeln!(s, "TAWC frames on screen after 1 refresh: {one}, 2: {two}, 3+: {more} (no time: {})", self.present_lost);
            }
            Some(Err(why)) => {
                let _ = writeln!(s, "TAWC frames on screen: n/a ({why})");
            }
            None => {
                let _ = writeln!(s, "TAWC frames on screen: n/a (nothing drawn)");
            }
        }
        let [one, two, more] = self.app_cadence;
        let _ = writeln!(s, "new app frame on screen after 1 refresh: {one}, 2: {two}, 3+: {more}; replaced unseen: {}", self.app_unseen);
        let _ = writeln!(s, "app frames arrive after the refresh started by: {}", self.arrival.summary());
        let _ = writeln!(s, "app frames held for their GPU: {}; ready at commit: {}, at the next refresh: {}", self.held.summary(), self.not_held, self.at_refresh);
        let _ = writeln!(s, "still on the GPU when a refresh started, ready after it by: {}", self.late.summary());
        let _ = writeln!(s, "app frames queued behind an undrawn one: {}", self.queued);
        let _ = writeln!(s, "app frames skipped to shorten the queue: {}; draws put off within the refresh: {}", self.shortened, self.late_draws);
        let [before, after] = self.touch_moves;
        let _ = writeln!(s, "finger moves sent before their refresh's callbacks: {before}, after them: {after}");
        let _ = writeln!(s, "callbacks waited for the finger's move: {}; none came: {}", self.touch_wait.summary(), self.touch_missed);
        let _ = writeln!(s, "frame callbacks sent early to a client that was behind: {}", self.late_callbacks);
        let _ = writeln!(s, "TAWC frame on screen after its vsync by: {}", self.present_after_vsync.summary());
        let _ = writeln!(s, "app frame on screen after it arrived by: {}", self.app_latency.summary());
        s
    }
}

/// Act on the control files when a guest touches them.
pub fn watch_control(handle: &LoopHandle<'static, TawcState>, state: &mut TawcState) {
    let watch = || -> Result<OwnedFd, Box<dyn std::error::Error>> {
        let dir = CString::new(crate::app_paths::get().share_dir.as_str())?;
        // SAFETY: plain libc calls; the new fd is owned right away.
        unsafe {
            let fd = libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC);
            if fd < 0 {
                return Err(std::io::Error::last_os_error().into());
            }
            let fd = OwnedFd::from_raw_fd(fd);
            let events = libc::IN_CREATE | libc::IN_DELETE | libc::IN_MOVED_TO;
            if libc::inotify_add_watch(fd.as_raw_fd(), dir.as_ptr(), events) < 0 {
                return Err(std::io::Error::last_os_error().into());
            }
            Ok(fd)
        }
    };
    let watched = watch().and_then(|fd| {
        let source = Generic::new(fd, Interest::READ, Mode::Level);
        handle
            .insert_source(source, |_, fd, state: &mut TawcState| {
                // Which file it was doesn't matter: they are looked at anyway.
                let mut events = [0u8; 4096];
                while unsafe { libc::read(fd.as_raw_fd(), events.as_mut_ptr().cast(), events.len()) } > 0 {}
                read_control(state);
                Ok(PostAction::Continue)
            })
            .map_err(|e| e.error.into())
    });
    if let Err(e) = watched {
        log::warn!("frame stats: cannot watch the share dir: {e}");
    }
    read_control(state);
}

fn read_control(state: &mut TawcState) {
    let dir = std::path::Path::new(&crate::app_paths::get().share_dir);
    let now_ns = monotonic_ns();
    if std::fs::remove_file(dir.join(START_FILE)).is_ok() {
        let _ = std::fs::remove_file(dir.join(REPORT_FILE));
        let period = state.output_refresh_period().as_nanos() as i64;
        let whole = std::fs::remove_file(dir.join(WHOLE_FILE)).is_ok();
        state.frame_stats.start(now_ns, period, whole);
        if whole {
            for host in state.hosts.values_mut() {
                host.last_frame = None;
            }
            state.needs_render = true;
        }
        log::info!("frame stats: started");
    }
    if std::fs::remove_file(dir.join(STOP_FILE)).is_ok() && state.frame_stats.enabled {
        let report = state.frame_stats.report(now_ns) + &state.frame_stats.seconds(now_ns);
        state.frame_stats.enabled = false;
        if let Err(e) = std::fs::write(dir.join(REPORT_FILE), report) {
            log::error!("frame stats: writing the report failed: {e}");
        }
    }
}

pub fn monotonic_ns() -> i64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: clock_gettime only writes the timespec.
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
    ts.tv_sec * 1_000_000_000 + ts.tv_nsec
}
