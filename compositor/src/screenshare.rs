//! Windows, or the Android screen, shared with a Linux app (a video call),
//! one [`Share`] each.
//! The ScreenCast portal (app/.../share/) starts and stops them; the
//! pictures go to `tawc-share` inside the distro, which publishes them as
//! a PipeWire stream. See notes/screen-sharing.md.
//!
//! A shared window is drawn a second time into a hardware buffer the CPU
//! can read, at most [`MAX_FPS`] times a second and only when it changed.
//! The copy thread waits for the GPU and puts the picture into the
//! stream's memory. While an app watches, the window counts as shown
//! (`DesktopRegistry::host_shown`), so it stays live behind other apps.
//!
//! Pictures of the Android screen come from the app side
//! (share/ScreenCapture.kt, [`screen_frame`]) and only use the copy thread
//! and the stream.

use std::collections::{HashMap, VecDeque};
use std::ffi::c_void;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::{mpsc, Arc};
use std::time::Duration;

use log::{info, warn};
use ndk::hardware_buffer::{HardwareBuffer, HardwareBufferDesc, HardwareBufferRef, HardwareBufferUsage};
use ndk::hardware_buffer_format::HardwareBufferFormat;
use smithay::backend::renderer::damage::OutputDamageTracker;
use smithay::backend::renderer::gles::GlesTexture;
use smithay::backend::renderer::{Bind, Color32F, Frame, Renderer};
use smithay::reexports::calloop::channel::{channel, Event as ChannelEvent, Sender};
use smithay::reexports::calloop::generic::Generic;
use smithay::reexports::calloop::timer::{TimeoutAction, Timer};
use smithay::reexports::calloop::{Interest, Mode, PostAction, RegistrationToken};
use smithay::utils::{Rectangle, Size, Transform};

use crate::compositor::TawcState;
use crate::frame_stats::monotonic_ns;
use crate::host::ActivityId;
use crate::share_frame::{copy_rows, copy_to_bgrx, stream_size};

/// Guest path `/usr/share/tawc/share.sock`.
const SOCKET: &str = "share.sock";
const MAX_FPS: i64 = 30;
/// A window keeps a new size this long before the stream takes it: the
/// on-screen keyboard resizes it in steps.
const SETTLE_NS: i64 = 300_000_000;
/// The last picture is sent again after this long without a change: should
/// it have got lost, nothing else would replace it.
const REPEAT: Duration = Duration::from_millis(500);

/// `AHARDWAREBUFFER_FORMAT_B8G8R8A8_UNORM`: not in the NDK, but known to
/// Android's allocator and drivers.
const BGRA: i32 = 5;

// screenshare/protocol.h
const MAGIC: u32 = 0x4853_5754;
const VERSION: u32 = 1;
const HELLO: u32 = 1;
const BUFFER: u32 = 2;
const GONE: u32 = 3;
const FREE: u32 = 4;
const STATE: u32 = 5;
const REMOTE: u32 = 6;
const FORMAT: u32 = 16;
const FRAME: u32 = 17;
const OPEN: u32 = 18;
type Message = [u32; 6];

#[derive(Default)]
pub struct Shares {
    listener: Option<RegistrationToken>,
    copier: Option<Copier>,
    /// Connections that haven't said which share they are for.
    strangers: Vec<(RawFd, RegistrationToken)>,
    list: Vec<Share>,
}

/// What is shared.
pub enum Source {
    Window(ActivityId),
    /// The Android screen, in pictures of this size.
    Screen((i32, i32)),
}

struct Share {
    token: u32,
    source: Source,
    conn: Option<(RawFd, RegistrationToken)>,
    /// The stream size last asked for, and one that is settling.
    size: (i32, i32),
    settling: Option<((i32, i32), i64)>,
    /// An app is receiving the stream.
    watching: bool,
    buffers: HashMap<u32, Arc<Buffer>>,
    free: VecDeque<u32>,
    /// Something was drawn since the last capture.
    dirty: bool,
    last_capture_ns: i64,
    last_callback_ns: i64,
    capture: Option<Capture>,
    /// The copy thread is at the last capture.
    copying: bool,
    repeat: Repeat,
    /// Who waits for a connection to PipeWire ([`open_remote`]).
    remote: Option<mpsc::Sender<Option<OwnedFd>>>,
    frames: u64,
    /// What sharing cost: on this thread, and on the copy thread.
    draw_ns: i64,
    copy_ns: i64,
}

/// Sending the last picture again ([`REPEAT`]).
#[derive(PartialEq)]
enum Repeat {
    No,
    /// A timer is running.
    Waiting,
    /// The next picture is the repeated one; it isn't repeated in turn.
    Due,
}

/// A stream buffer: `tawc-share`'s memfd, mapped here too.
struct Buffer {
    memory: *mut c_void,
    len: usize,
    stride: usize,
    size: (i32, i32),
}

// SAFETY: plain shared memory. One copy at a time writes to it
// (`Share::copying`), nothing here reads it.
unsafe impl Send for Buffer {}
unsafe impl Sync for Buffer {}

impl Buffer {
    fn map(fd: &OwnedFd, stride: u32, len: u32, size: (u32, u32)) -> io::Result<Self> {
        let (w, h) = size;
        let valid = w > 0 && h > 0 && w <= 16384 && h <= 16384 && stride >= w * 4
            && u64::from(stride) * u64::from(h) <= u64::from(len);
        // SAFETY: fstat only writes `stat`; the mapping is checked below.
        unsafe {
            let mut stat: libc::stat = std::mem::zeroed();
            if libc::fstat(fd.as_raw_fd(), &mut stat) != 0 {
                return Err(io::Error::last_os_error());
            }
            if !valid || (stat.st_size as u64) < u64::from(len) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            let memory = libc::mmap(
                std::ptr::null_mut(), len as usize, libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED, fd.as_raw_fd(), 0,
            );
            if memory == libc::MAP_FAILED {
                return Err(io::Error::last_os_error());
            }
            Ok(Self { memory, len: len as usize, stride: stride as usize, size: (w as i32, h as i32) })
        }
    }
}

impl Drop for Buffer {
    fn drop(&mut self) {
        // SAFETY: mapped in `map`, unmapped once.
        unsafe { libc::munmap(self.memory, self.len) };
    }
}

/// GPU side of a share, for one stream size.
struct Capture {
    size: (i32, i32),
    /// Host size and output scale the damage tracker was made for.
    source: ((i32, i32), f64),
    picture: HardwareBufferRef,
    /// `picture` has the stream's byte order.
    bgra: bool,
    /// Draws into `picture`.
    texture: GlesTexture,
    damage: OutputDamageTracker,
}

// SAFETY: as `OutputHost`, only touched on the compositor thread.
unsafe impl Send for Capture {}

impl Capture {
    fn new(render: &mut crate::render::RenderState, size: (i32, i32), source: ((i32, i32), f64)) -> Result<Self, String> {
        // In the stream's byte order the copy thread needn't touch every
        // pixel. Where the driver can't, it swaps red and blue.
        let swapped = Self::target(render, size, HardwareBufferFormat::from(BGRA))
            .and_then(|(picture, mut texture)| {
                blue_first(render, &picture, &mut texture, size)?;
                Ok((picture, texture))
            });
        let bgra = swapped.is_ok();
        let (picture, texture) = match swapped {
            Ok(target) => target,
            Err(e) => {
                info!("share: no BGRA pictures: {e}");
                Self::target(render, size, HardwareBufferFormat::R8G8B8A8_UNORM)?
            }
        };
        let damage = crate::render::share_damage_tracker(size, source);
        Ok(Self { size, source, picture, bgra, texture, damage })
    }

    /// A buffer the CPU can read, and the texture that draws into it.
    fn target(
        render: &mut crate::render::RenderState,
        size: (i32, i32),
        format: HardwareBufferFormat,
    ) -> Result<(HardwareBufferRef, GlesTexture), String> {
        let picture = HardwareBuffer::allocate(HardwareBufferDesc {
            width: size.0 as u32,
            height: size.1 as u32,
            layers: 1,
            format,
            // Often: memory the CPU reads at full speed. Pixels read back
            // through GL came from uncached memory, 40 ms a picture.
            usage: HardwareBufferUsage::CPU_READ_OFTEN
                | HardwareBufferUsage::GPU_FRAMEBUFFER
                | HardwareBufferUsage::GPU_SAMPLED_IMAGE,
            stride: 0,
        })
        .map_err(|e| format!("picture buffer: {e}"))?;
        render.renderer.with_context(|_| ()).map_err(|e| e.to_string())?;
        let display = **render.egl_display.get_display_handle() as *const c_void;
        let texture = render.importer.import_ahb_target(&render.renderer, display, picture.as_ptr(), size.0, size.1)?;
        Ok((picture, texture))
    }
}

/// Draw red into `picture` and look at its first pixel: an error unless
/// the driver stored it as BGRA.
fn blue_first(
    render: &mut crate::render::RenderState,
    picture: &HardwareBufferRef,
    texture: &mut GlesTexture,
    size: (i32, i32),
) -> Result<(), String> {
    let size = Size::from(size);
    let mut red = || -> Result<_, smithay::backend::renderer::gles::GlesError> {
        let mut target = render.renderer.bind(texture)?;
        let mut frame = render.renderer.render(&mut target, size, Transform::Normal)?;
        frame.clear(Color32F::new(1.0, 0.0, 0.0, 1.0), &[Rectangle::from_size(size)])?;
        frame.finish()
    };
    let drawn = red().map_err(|e| e.to_string())?;
    drawn.wait().map_err(|e| e.to_string())?;
    let pixels = picture.lock(HardwareBufferUsage::CPU_READ_OFTEN, None, None).map_err(|e| e.to_string())?;
    // SAFETY: the locked buffer has at least one pixel.
    let first = unsafe { *(pixels as *const [u8; 4]) };
    picture.unlock().map_err(|e| e.to_string())?;
    if first == [0, 0, 255, 255] {
        Ok(())
    } else {
        Err(format!("red is {first:?}"))
    }
}

/// A picture of the Android screen, borrowed from the thread that waits in
/// `nativeShareFrame`. That wait ends when this is dropped.
pub struct ScreenPicture {
    memory: *const u8,
    len: usize,
    stride: usize,
    size: (i32, i32),
    copied: mpsc::Sender<()>,
}

// SAFETY: the memory stays valid and unchanged until this is dropped.
unsafe impl Send for ScreenPicture {}

impl ScreenPicture {
    /// `None` if `size` doesn't fit into the `len` bytes at `memory`.
    pub fn new(memory: *const u8, len: usize, stride: i32, size: (i32, i32)) -> Option<(Self, mpsc::Receiver<()>)> {
        let (w, h) = (usize::try_from(size.0).ok()?, usize::try_from(size.1).ok()?);
        let stride = usize::try_from(stride).ok()?;
        // The last row may end with its last pixel.
        if memory.is_null() || w == 0 || h == 0 || stride < w * 4 || len < stride * (h - 1) + w * 4 {
            return None;
        }
        let (copied, done) = mpsc::channel();
        Some((Self { memory, len, stride, size, copied }, done))
    }
}

enum Picture {
    /// A shared window. The fence signals when the GPU has drawn it;
    /// `None`: it has. The flag: it is BGRA, not RGBA.
    Window(HardwareBufferRef, Option<OwnedFd>, bool),
    Screen(ScreenPicture),
}

/// One picture to copy into the stream's memory, which has its size.
struct Job {
    share: u32,
    id: u32,
    picture: Picture,
    to: Arc<Buffer>,
}

// SAFETY: AHardwareBuffer is reference-counted and lockable on any thread.
unsafe impl Send for Job {}

struct Done {
    share: u32,
    id: u32,
    /// Copying took this long, or failed.
    result: Result<i64, String>,
}

/// The copy thread. It ends when this is dropped, and its event source
/// with it.
struct Copier {
    jobs: mpsc::Sender<Job>,
}

impl Copier {
    fn start(data: &TawcState) -> io::Result<Self> {
        let (jobs, todo) = mpsc::channel::<Job>();
        let (finished, channel): (Sender<Done>, _) = channel();
        std::thread::Builder::new().name("tawc-share-copy".into()).spawn(move || {
            for job in todo {
                let (share, id) = (job.share, job.id);
                let result = copy(job);
                if finished.send(Done { share, id, result }).is_err() {
                    return;
                }
            }
        })?;
        data.loop_handle()
            .insert_source(channel, |event, _, data: &mut TawcState| {
                if let ChannelEvent::Msg(done) = event {
                    copied(data, done);
                }
            })
            .map_err(|e| io::Error::other(e.to_string()))?;
        Ok(Self { jobs })
    }
}

/// Copy thread: wait for the GPU if need be, then copy. Returns the copy's
/// time.
fn copy(job: Job) -> Result<i64, String> {
    let to = &job.to;
    let (w, h) = (to.size.0 as usize, to.size.1 as usize);
    // SAFETY: `to` is `len` mapped bytes and holds `h` of its rows
    // (`Buffer::map`), and only this thread writes to it.
    let target = unsafe { std::slice::from_raw_parts_mut(to.memory as *mut u8, to.len) };
    match job.picture {
        Picture::Window(picture, drawn, bgra) => {
            let stride = picture.describe().stride as usize * 4;
            if stride < w * 4 {
                return Err(format!("picture stride {stride}"));
            }
            if let Some(drawn) = &drawn {
                let mut wait = libc::pollfd { fd: drawn.as_raw_fd(), events: libc::POLLIN, revents: 0 };
                // SAFETY: one valid pollfd. A GPU that hangs ends in the lock below.
                unsafe { libc::poll(&mut wait, 1, 1000) };
            }
            let started = monotonic_ns();
            let pixels = picture
                .lock(HardwareBufferUsage::CPU_READ_OFTEN, drawn, None)
                .map_err(|e| format!("picture: {e}"))?;
            // SAFETY: the locked buffer has `h` rows of `stride` bytes.
            let from = unsafe { std::slice::from_raw_parts(pixels as *const u8, stride * h) };
            let copy = if bgra { copy_rows } else { copy_to_bgrx };
            copy(from, stride, target, to.stride, w, h);
            picture.unlock().map_err(|e| format!("picture: {e}"))?;
            Ok(monotonic_ns() - started)
        }
        Picture::Screen(picture) => {
            let started = monotonic_ns();
            // SAFETY: `ScreenPicture` is valid until dropped.
            let from = unsafe { std::slice::from_raw_parts(picture.memory, picture.len) };
            copy_to_bgrx(from, picture.stride, target, to.stride, w, h);
            let _ = picture.copied.send(());
            Ok(monotonic_ns() - started)
        }
    }
}

/// The copy thread finished a picture: pass it on.
fn copied(data: &mut TawcState, done: Done) {
    let Some(i) = data.shares.index(done.share) else { return };
    let share = &mut data.shares.list[i];
    share.copying = false;
    let sent = done.result.and_then(|ns| {
        // Gone meanwhile: the stream has another size now.
        if !share.buffers.contains_key(&done.id) {
            share.redraw();
            return Ok(());
        }
        share.frames += 1;
        share.copy_ns += ns;
        share.send([FRAME, done.id, 0, 0, 0, 0])
    });
    if let Err(e) = sent {
        warn!("share: {e}");
        stop(data, done.share);
    }
}

impl Shares {
    fn index(&self, token: u32) -> Option<usize> {
        self.list.iter().position(|share| share.token == token)
    }

    /// An app receives a shared window: ticks go on without a host on screen.
    pub fn watched(&self) -> bool {
        self.list.iter().any(|share| share.window_watched().is_some())
    }

    /// Something was committed or drawn: look at the shared windows again.
    pub fn mark_dirty(&mut self) {
        for share in &mut self.list {
            share.dirty = true;
        }
    }

    /// There is work for the next refresh.
    pub fn needs_tick(&self) -> bool {
        self.list.iter().any(|share| {
            let can_draw = share.dirty && !share.copying && !share.free.is_empty();
            share.window_watched().is_some() && (share.settling.is_some() || can_draw)
        })
    }

    fn copy(&self, job: Job) -> Result<(), String> {
        self.copier.as_ref().ok_or("no copy thread")?.jobs.send(job).map_err(|_| "no copy thread".to_string())
    }

    /// The watched windows that get no frame callbacks this refresh when
    /// they aren't on screen: there they need no more than [`MAX_FPS`].
    pub fn held_callbacks(&mut self, time_ns: i64, period_ns: i64) -> Vec<ActivityId> {
        let mut held = Vec::new();
        for share in &mut self.list {
            let Some(host) = share.window_watched().cloned() else { continue };
            if due(share.last_callback_ns, time_ns, period_ns) {
                share.last_callback_ns = time_ns;
            } else {
                held.push(host);
            }
        }
        held
    }
}

/// The stream's next frame is due at the refresh `now_ns`.
fn due(last_ns: i64, now_ns: i64, period_ns: i64) -> bool {
    now_ns - last_ns >= 1_000_000_000 / MAX_FPS - period_ns / 2
}

/// Share `source` as `token`. `None` if there is no such window or the
/// socket can't be opened; else the stream's first size.
pub fn start(data: &mut TawcState, token: u32, source: Source) -> Option<(i32, i32)> {
    let size = match &source {
        Source::Window(host) => {
            let physical = data.hosts.get(host)?.physical_size;
            if !data.desktop.any_window_for_host(host) || physical.w <= 0 || physical.h <= 0 {
                return None;
            }
            stream_size((physical.w, physical.h))
        }
        Source::Screen(size) if size.0 > 0 && size.1 > 0 => *size,
        Source::Screen(_) => return None,
    };
    if data.shares.listener.is_none() {
        match listen(data) {
            Ok(listener) => data.shares.listener = Some(listener),
            Err(e) => {
                warn!("share: no socket: {e}");
                return None;
            }
        }
    }
    if data.shares.copier.is_none() {
        match Copier::start(data) {
            Ok(copier) => data.shares.copier = Some(copier),
            Err(e) => {
                warn!("share: no copy thread: {e}");
                return None;
            }
        }
    }
    data.shares.list.push(Share {
        token,
        source,
        conn: None,
        size,
        settling: None,
        watching: false,
        buffers: HashMap::new(),
        free: VecDeque::new(),
        dirty: true,
        last_capture_ns: 0,
        last_callback_ns: 0,
        capture: None,
        copying: false,
        repeat: Repeat::No,
        remote: None,
        frames: 0,
        draw_ns: 0,
        copy_ns: 0,
    });
    Some(size)
}

/// End share `token`. `tawc-share` sees the socket close and exits, which
/// is how the app side learns of an end that started here.
pub fn stop(data: &mut TawcState, token: u32) {
    let Some(i) = data.shares.index(token) else { return };
    let share = data.shares.list.remove(i);
    if let Some((_, source)) = share.conn {
        data.loop_handle().remove(source);
    }
    let each = |ns: i64| ns as f64 / 1e6 / share.frames.max(1) as f64;
    info!(
        "share ended: {} frames, {:.1} ms to draw and {:.1} ms to copy each",
        share.frames, each(share.draw_ns), each(share.copy_ns)
    );
    if data.shares.list.is_empty() {
        if let Some(listener) = data.shares.listener.take() {
            data.loop_handle().remove(listener);
        }
        data.shares.copier = None;
        let _ = std::fs::remove_file(socket_path());
    }
    sync_shared_hosts(data);
}

/// A connection to the PipeWire of share `token`'s distro, for the app
/// that watches it; `tawc-share` opens it. Dropping `response` means none.
pub fn open_remote(data: &mut TawcState, token: u32, response: mpsc::Sender<Option<OwnedFd>>) {
    let Some(i) = data.shares.index(token) else { return };
    let share = &mut data.shares.list[i];
    if share.conn.is_some() && share.send([OPEN, 0, 0, 0, 0, 0]).is_ok() {
        share.remote = Some(response);
    }
}

/// End the shares whose window is gone. After every dispatch.
pub fn retain_live(data: &mut TawcState) {
    let gone: Vec<u32> = data
        .shares
        .list
        .iter()
        .filter(|share| match &share.source {
            Source::Window(host) => !data.hosts.contains_key(host) || !data.desktop.any_window_for_host(host),
            Source::Screen(_) => false,
        })
        .map(|share| share.token)
        .collect();
    for token in gone {
        stop(data, token);
    }
}

/// Tell the desktop which windows are watched, and their apps whether
/// they are suspended.
fn sync_shared_hosts(data: &mut TawcState) {
    let shared = data.shares.list.iter().filter_map(|share| share.window_watched().cloned()).collect();
    for host in data.desktop.set_shared_hosts(shared) {
        crate::event_loop::sync_host_toplevel_states(data, &host);
    }
    data.sync_desktop_hosts();
}

/// One refresh: draw the shared windows that changed and are due.
pub fn tick(data: &mut TawcState, time_ns: i64) {
    if data.shares.list.is_empty() {
        return;
    }
    let mut failed = Vec::new();
    for i in 0..data.shares.list.len() {
        let Some(host) = data.shares.list[i].window_watched().cloned() else { continue };
        // Taken out so it can be used next to `&mut data`.
        let mut share = data.shares.list.remove(i);
        if let Err(e) = tick_share(data, &mut share, &host, time_ns) {
            warn!("share: {e}");
            failed.push(share.token);
        }
        data.shares.list.insert(i, share);
    }
    for token in failed {
        stop(data, token);
    }
}

fn tick_share(data: &mut TawcState, share: &mut Share, host: &ActivityId, time_ns: i64) -> Result<(), String> {
    let Some(output) = data.hosts.get(host) else { return Ok(()) };
    let physical = (output.physical_size.w, output.physical_size.h);
    let scale = output.scale.fractional();

    let want = stream_size(physical);
    share.settling = match share.settling {
        _ if want == share.size => None,
        Some((size, since)) if size == want => {
            if time_ns - since >= SETTLE_NS {
                share.resize(want)?;
                None
            } else {
                share.settling
            }
        }
        _ => Some((want, time_ns)),
    };

    let period_ns = data.output_refresh_period().as_nanos() as i64;
    if share.copying || !share.dirty || !due(share.last_capture_ns, time_ns, period_ns) {
        return Ok(());
    }
    let Some((id, to)) = share.free.front().and_then(|id| Some((*id, share.buffers.get(id)?.clone()))) else {
        return Ok(());
    };
    let started = monotonic_ns();
    let (size, source) = (to.size, (physical, scale));
    if share.capture.as_ref().is_none_or(|capture| capture.size != size || capture.source != source) {
        let render = data.render.get().ok_or("no renderer")?;
        share.capture = Some(Capture::new(render, size, source)?);
    }
    let capture = share.capture.as_mut().ok_or("no capture")?;
    share.dirty = false;
    let drawn = crate::render::draw_shared_host(
        data, host, &mut capture.texture, size, source, &mut capture.damage,
    )
    .map_err(|e| e.to_string())?;
    let Some(drawn) = drawn else { return Ok(()) };
    let fence = drawn.export();
    if fence.is_none() {
        let _ = drawn.wait();
    }
    share.last_capture_ns = time_ns;
    let picture = Picture::Window(capture.picture.clone(), fence, capture.bgra);
    share.free.pop_front();
    share.copying = true;
    data.shares.copy(Job { share: share.token, id, picture, to })?;
    // On screen, the frame there answers it.
    if !data.desktop.host_on_screen(&data.hosts, host) {
        crate::render::report_presentation_feedback(data, host, Duration::from_nanos(time_ns.max(0) as u64));
    }
    share.draw_ns += monotonic_ns() - started;
    match share.repeat {
        Repeat::No => {
            share.repeat = Repeat::Waiting;
            repeat_later(data, share.token);
        }
        Repeat::Waiting => {}
        Repeat::Due => share.repeat = Repeat::No,
    }
    Ok(())
}

/// A picture of the Android screen for share `token`. It is dropped, and
/// the app side tries again, while the stream can't take one.
pub fn screen_frame(data: &mut TawcState, token: u32, picture: ScreenPicture) {
    let Some(i) = data.shares.index(token) else { return };
    let share = &mut data.shares.list[i];
    if !share.watching || share.copying {
        return;
    }
    let sent = if picture.size != share.size {
        // The screen turned. The stream's next buffers have the new size.
        share.resize(picture.size)
    } else {
        let Some((id, to)) = share.free.front().and_then(|id| Some((*id, share.buffers.get(id)?.clone()))) else {
            return;
        };
        if to.size != picture.size {
            return;
        }
        share.free.pop_front();
        share.copying = true;
        data.shares.copy(Job { share: token, id, picture: Picture::Screen(picture), to })
    };
    if let Err(e) = sent {
        warn!("share: {e}");
        stop(data, token);
    }
}

/// Once share `token` has been still for [`REPEAT`], draw it once more.
fn repeat_later(data: &TawcState, token: u32) {
    let timer = Timer::from_duration(REPEAT);
    let inserted = data.loop_handle().insert_source(timer, move |_, _, data: &mut TawcState| {
        let Some(i) = data.shares.index(token) else { return TimeoutAction::Drop };
        let share = &mut data.shares.list[i];
        let still = Duration::from_nanos((monotonic_ns() - share.last_capture_ns).max(0) as u64);
        if still < REPEAT {
            return TimeoutAction::ToDuration(REPEAT - still);
        }
        share.repeat = Repeat::Due;
        share.redraw();
        TimeoutAction::Drop
    });
    if let Err(e) = inserted {
        warn!("share: {e}");
    }
}

impl Share {
    /// The shared window, while an app is watching it.
    fn window_watched(&self) -> Option<&ActivityId> {
        match &self.source {
            Source::Window(host) if self.watching => Some(host),
            _ => None,
        }
    }

    /// Ask for a stream of `size`; its buffers follow.
    fn resize(&mut self, size: (i32, i32)) -> Result<(), String> {
        self.size = size;
        self.send([FORMAT, size.0 as u32, size.1 as u32, MAX_FPS as u32, 0, 0])
    }

    /// The next capture counts as changed whatever the window shows.
    fn redraw(&mut self) {
        self.dirty = true;
        if let Some(capture) = &mut self.capture {
            capture.damage = crate::render::share_damage_tracker(capture.size, capture.source);
        }
    }

    fn send(&self, message: Message) -> Result<(), String> {
        let Some((fd, _)) = self.conn else { return Ok(()) };
        // SAFETY: `message` is 24 plain bytes; `fd` lives while `conn` does.
        let n = unsafe {
            libc::send(
                fd, message.as_ptr() as *const c_void, std::mem::size_of::<Message>(),
                libc::MSG_NOSIGNAL | libc::MSG_DONTWAIT,
            )
        };
        if n == std::mem::size_of::<Message>() as isize {
            Ok(())
        } else {
            Err(format!("tawc-share: {}", io::Error::last_os_error()))
        }
    }

    fn receive(&mut self, message: Message, fd: Option<OwnedFd>) -> Result<(), String> {
        let [op, a, b, c, d, e] = message;
        match op {
            BUFFER => {
                let fd = fd.ok_or("a buffer without memory")?;
                let buffer = Buffer::map(&fd, b, c, (d, e)).map_err(|e| format!("buffer: {e}"))?;
                self.buffers.insert(a, Arc::new(buffer));
            }
            GONE => {
                self.buffers.remove(&a);
                self.free.retain(|id| *id != a);
            }
            FREE => {
                if self.buffers.contains_key(&a) && !self.free.contains(&a) {
                    self.free.push_back(a);
                }
            }
            REMOTE => {
                if let Some(response) = self.remote.take() {
                    let _ = response.send(fd);
                }
            }
            STATE => {
                self.watching = a != 0;
                // Whoever starts watching has nothing yet.
                self.redraw();
            }
            _ => {}
        }
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Socket
// ---------------------------------------------------------------------------

fn socket_path() -> String {
    format!("{}/{SOCKET}", crate::app_paths::get().share_dir)
}

fn listen(data: &mut TawcState) -> io::Result<RegistrationToken> {
    let path = socket_path();
    let _ = std::fs::remove_file(&path);
    // SAFETY: plain socket calls; the fd is owned right away.
    let fd = unsafe {
        let fd = libc::socket(libc::AF_UNIX, libc::SOCK_SEQPACKET | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, 0);
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let fd = OwnedFd::from_raw_fd(fd);
        let mut address: libc::sockaddr_un = std::mem::zeroed();
        address.sun_family = libc::AF_UNIX as libc::sa_family_t;
        if path.len() >= address.sun_path.len() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        for (to, from) in address.sun_path.iter_mut().zip(path.bytes()) {
            *to = from as _;
        }
        let len = std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t;
        if libc::bind(fd.as_raw_fd(), &address as *const _ as *const libc::sockaddr, len) != 0
            || libc::listen(fd.as_raw_fd(), 4) != 0
        {
            return Err(io::Error::last_os_error());
        }
        fd
    };
    data.loop_handle()
        .insert_source(Generic::new(fd, Interest::READ, Mode::Level), |_, listener, data: &mut TawcState| {
            accept(data, listener.as_raw_fd());
            Ok(PostAction::Continue)
        })
        .map_err(|e| io::Error::other(e.to_string()))
}

fn accept(data: &mut TawcState, listener: RawFd) {
    // SAFETY: plain socket calls; the fd is owned right away.
    let conn = unsafe {
        let fd = libc::accept4(
            listener, std::ptr::null_mut(), std::ptr::null_mut(), libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
        );
        if fd < 0 {
            return;
        }
        let fd = OwnedFd::from_raw_fd(fd);
        let mut peer: libc::ucred = std::mem::zeroed();
        let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
        let known = libc::getsockopt(
            fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_PEERCRED, &mut peer as *mut _ as *mut c_void, &mut len,
        ) == 0;
        if !known || peer.uid != libc::getuid() {
            return;
        }
        fd
    };
    let fd = conn.as_raw_fd();
    // Says which share it is for in its first message.
    let mut token = None;
    let source = Generic::new(conn, Interest::READ, Mode::Level);
    let inserted = data.loop_handle().insert_source(source, move |_, conn, data: &mut TawcState| {
        let fd = conn.as_raw_fd();
        loop {
            match receive(fd) {
                Ok(Some((message, _))) if token.is_none() => {
                    token = hello(data, fd, message);
                    if token.is_none() {
                        return Ok(PostAction::Remove);
                    }
                }
                Ok(Some((message, memory))) => {
                    let Some(i) = token.and_then(|token| data.shares.index(token)) else {
                        return Ok(PostAction::Remove);
                    };
                    let result = data.shares.list[i].receive(message, memory);
                    if message[0] == STATE {
                        sync_shared_hosts(data);
                    }
                    if let Err(e) = result {
                        warn!("share: {e}");
                        return Ok(leave(data, fd, token));
                    }
                }
                Ok(None) => return Ok(PostAction::Continue),
                Err(_) => return Ok(leave(data, fd, token)),
            }
        }
    });
    match inserted {
        Ok(source) => data.shares.strangers.push((fd, source)),
        Err(e) => warn!("share: {e}"),
    }
}

/// The first message on `fd`: attach it to its share and say what to
/// stream. `None`: not for us.
fn hello(data: &mut TawcState, fd: RawFd, message: Message) -> Option<u32> {
    let stranger = data.shares.strangers.iter().position(|(other, _)| *other == fd)?;
    let (_, source) = data.shares.strangers.remove(stranger);
    let [op, magic, version, token, ..] = message;
    if (op, magic, version) != (HELLO, MAGIC, VERSION) {
        return None;
    }
    let i = data.shares.index(token)?;
    let share = &mut data.shares.list[i];
    if share.conn.is_some() {
        return None;
    }
    share.conn = Some((fd, source));
    share.resize(share.size).ok()?;
    Some(token)
}

/// `tawc-share` on `fd` is gone or talks nonsense: end its share. The
/// source removes itself.
fn leave(data: &mut TawcState, fd: RawFd, token: Option<u32>) -> PostAction {
    data.shares.strangers.retain(|(other, _)| *other != fd);
    if let Some(i) = token.and_then(|token| data.shares.index(token)) {
        data.shares.list[i].conn = None;
        let token = data.shares.list[i].token;
        stop(data, token);
    }
    PostAction::Remove
}

/// The next message and the fd that came with it. `None`: nothing there.
fn receive(fd: RawFd) -> io::Result<Option<(Message, Option<OwnedFd>)>> {
    let mut message: Message = [0; 6];
    let mut control = [0u64; 8];
    // SAFETY: recvmsg writes into the two buffers described by `header`;
    // received fds are owned right away.
    unsafe {
        let mut iov = libc::iovec {
            iov_base: message.as_mut_ptr() as *mut c_void,
            iov_len: std::mem::size_of::<Message>(),
        };
        let mut header: libc::msghdr = std::mem::zeroed();
        header.msg_iov = &mut iov;
        header.msg_iovlen = 1;
        header.msg_control = control.as_mut_ptr() as *mut c_void;
        header.msg_controllen = std::mem::size_of_val(&control) as _;
        let n = libc::recvmsg(fd, &mut header, libc::MSG_DONTWAIT | libc::MSG_CMSG_CLOEXEC);
        if n < 0 {
            let e = io::Error::last_os_error();
            return match e.kind() {
                io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted => Ok(None),
                _ => Err(e),
            };
        }
        let mut memory = None;
        let mut cmsg = libc::CMSG_FIRSTHDR(&header);
        while !cmsg.is_null() {
            if (*cmsg).cmsg_level == libc::SOL_SOCKET && (*cmsg).cmsg_type == libc::SCM_RIGHTS {
                let fds = libc::CMSG_DATA(cmsg) as *const RawFd;
                let bytes = (*cmsg).cmsg_len as usize - libc::CMSG_LEN(0) as usize;
                for i in 0..bytes / std::mem::size_of::<RawFd>() {
                    memory = Some(OwnedFd::from_raw_fd(fds.add(i).read_unaligned()));
                }
            }
            cmsg = libc::CMSG_NXTHDR(&header, cmsg);
        }
        if n as usize != std::mem::size_of::<Message>() {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        Ok(Some((message, memory)))
    }
}
