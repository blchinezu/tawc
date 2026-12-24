//! A camera picture (`YUV_420_888`, any strides) as the I420 frame a Linux
//! program reads: turned, cropped or fitted, scaled. What goes where comes
//! as a plan from `YuvGather.kt`, the only place that knows the geometry;
//! here it is only carried out fast. See notes/camera.md. Plain std except
//! for the JNI part, so host-testable:
//! `rustc --edition 2021 --test compositor/src/camera_frame.rs`.

const Y_BLACK: u8 = 16;
const C_GREY: u8 = 128;

/// A plan starts with the frame's width and height, then x, y, width and
/// height of the part the picture covers, all even. The source offsets of
/// that part's rows and columns follow, for luma, then for chroma at half
/// the size: a sample comes from `rows[y] + cols[x]`.
const HEAD: usize = 6;

/// So many columns at a time when they run across the source's rows: the
/// source lines in use then fit the first level cache.
const TILE: usize = 32;

struct Map<'a> {
    x: usize,
    y: usize,
    rows: &'a [i32],
    cols: &'a [i32],
}

/// Fill `out` as `plan` says. False, with nothing written, if the plan
/// doesn't fit the planes or `out`.
pub fn convert(plan: &[i32], y: &[u8], u: &[u8], v: &[u8], out: &mut [u8]) -> bool {
    if plan.len() < HEAD || plan[..HEAD].iter().any(|n| !(0..=8192).contains(n) || n % 2 != 0) {
        return false;
    }
    let head = |i: usize| plan[i] as usize;
    let (w, h, vx, vy, vw, vh) = (head(0), head(1), head(2), head(3), head(4), head(5));
    let (luma, chroma) = (w * h, w * h / 4);
    if vw == 0
        || vh == 0
        || vx + vw > w
        || vy + vh > h
        || plan.len() != HEAD + (vw + vh) / 2 * 3
        || out.len() < luma + 2 * chroma
    {
        return false;
    }
    let (rows, rest) = plan[HEAD..].split_at(vh);
    let (cols, rest) = rest.split_at(vw);
    let (crows, ccols) = rest.split_at(vh / 2);
    let ymap = Map { x: vx, y: vy, rows, cols };
    let cmap = Map { x: vx / 2, y: vy / 2, rows: crows, cols: ccols };
    if !ymap.inside(y.len()) || !cmap.inside(u.len().min(v.len())) {
        return false;
    }
    let (oy, rest) = out.split_at_mut(luma);
    let (ou, rest) = rest.split_at_mut(chroma);
    gather([y], &ymap, [oy], w, Y_BLACK);
    gather([u, v], &cmap, [ou, &mut rest[..chroma]], w / 2, C_GREY);
    true
}

impl Map<'_> {
    /// Every sample lies within a plane of `len` bytes.
    fn inside(&self, len: usize) -> bool {
        let ((r0, r1), (c0, c1)) = (span(self.rows), span(self.cols));
        r0 + c0 >= 0 && r1 + c1 < len as i64
    }
}

fn span(offsets: &[i32]) -> (i64, i64) {
    let min = offsets.iter().min().copied().unwrap_or(0);
    let max = offsets.iter().max().copied().unwrap_or(0);
    (min.into(), max.into())
}

/// The distance between neighbours where it is the same all along, else 0.
fn step(offsets: &[i32]) -> i64 {
    let gap = |p: &[i32]| i64::from(p[1]) - i64::from(p[0]);
    match offsets.windows(2).next().map(gap) {
        Some(d) if offsets.windows(2).all(|p| gap(p) == d) => d,
        _ => 0,
    }
}

/// Gather planes of one shape. They go row by row together: U and V are
/// usually interleaved, so the second finds its samples in the cache.
/// `map` was checked with [`Map::inside`].
fn gather<const N: usize>(src: [&[u8]; N], map: &Map, mut out: [&mut [u8]; N], w: usize, fill: u8) {
    let (top, end) = (map.y * w, (map.y + map.rows.len()) * w);
    let right = map.x + map.cols.len();
    for o in &mut out {
        o[..top].fill(fill);
        o[end..].fill(fill);
        if right - map.x < w {
            for row in o[top..end].chunks_exact_mut(w) {
                row[..map.x].fill(fill);
                row[right..].fill(fill);
            }
        }
    }
    let step = step(map.cols);
    if matches!(step, 1 | 2 | -1 | -2) {
        for (i, r) in map.rows.iter().enumerate() {
            let first = (i64::from(*r) + i64::from(map.cols[0])) as usize;
            for (s, o) in src.iter().zip(&mut out) {
                line(s, first, step, &mut o[top + i * w..][map.x..right]);
            }
        }
        return;
    }
    let ((r0, r1), (c0, c1)) = (span(map.rows), span(map.cols));
    let tile = if c1 - c0 > r1 - r0 { TILE } else { map.cols.len() };
    for (t, cols) in map.cols.chunks(tile).enumerate() {
        for (i, r) in map.rows.iter().enumerate() {
            for (s, o) in src.iter().zip(&mut out) {
                let to = &mut o[top + i * w + map.x + t * tile..][..cols.len()];
                for (d, c) in to.iter_mut().zip(cols) {
                    // Safety: `inside` checked the smallest and largest sum.
                    *d = unsafe { *s.get_unchecked((*r as isize + *c as isize) as usize) };
                }
            }
        }
    }
}

/// One row from evenly spaced samples, `first` being the leftmost one's
/// offset. Plain loops over exact slices, which the compiler turns into
/// vector code.
fn line(src: &[u8], first: usize, step: i64, out: &mut [u8]) {
    let n = out.len();
    let reach = (n - 1) * step.unsigned_abs() as usize;
    let s = if step > 0 { &src[first..=first + reach] } else { &src[first - reach..=first] };
    match step {
        1 => out.copy_from_slice(s),
        -1 => {
            for (d, v) in out.iter_mut().zip(s.iter().rev()) {
                *d = *v;
            }
        }
        // Safety, both: s holds 2 * (n - 1) + 1 bytes and i < n.
        2 => {
            for (i, d) in out.iter_mut().enumerate() {
                *d = unsafe { *s.get_unchecked(2 * i) };
            }
        }
        _ => {
            for (i, d) in out.iter_mut().rev().enumerate() {
                *d = unsafe { *s.get_unchecked(2 * i) };
            }
        }
    }
}

/// JNI: `NativeBridge.nativeCamera*`.
#[cfg(target_os = "android")]
mod jni_api {
    use jni::objects::{JByteBuffer, JClass, JIntArray};
    use jni::sys::{jboolean, jint, jobject};
    use jni::JNIEnv;

    /// The memory of a direct buffer, or None.
    fn memory(env: &JNIEnv, b: &JByteBuffer) -> Option<(*mut u8, usize)> {
        let at = env.get_direct_buffer_address(b).ok()?;
        Some((at, env.get_direct_buffer_capacity(b).ok()?))
    }

    /// Convert one picture into the direct buffer `out`. False if it can't:
    /// the caller then does it the slow way.
    #[no_mangle]
    pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCameraFrame(
        env: JNIEnv,
        _class: JClass,
        plan: JIntArray,
        y: JByteBuffer,
        u: JByteBuffer,
        v: JByteBuffer,
        out: JByteBuffer,
    ) -> jboolean {
        let Ok(len) = env.get_array_length(&plan) else { return 0 };
        let mut table = vec![0; len.max(0) as usize];
        if env.get_int_array_region(&plan, 0, &mut table).is_err() {
            return 0;
        }
        let (Some(y), Some(u), Some(v), Some(out)) =
            (memory(&env, &y), memory(&env, &u), memory(&env, &v), memory(&env, &out))
        else {
            return 0;
        };
        // Safety: the caller keeps the camera's image and `out` open until
        // this returns. The program may look at `out` too early: it then
        // sees half a picture, its own fault.
        let done = unsafe {
            let from = |(at, len): (*mut u8, usize)| std::slice::from_raw_parts(at.cast_const(), len);
            super::convert(&table, from(y), from(u), from(v), std::slice::from_raw_parts_mut(out.0, out.1))
        };
        done.into()
    }

    /// Map `size` bytes of a program's frame buffers (a memfd; `fd` stays
    /// the caller's) as a direct buffer, or null. Only a memfd sealed
    /// against shrinking: touching a page that is gone would kill the app.
    #[no_mangle]
    pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCameraMap(
        mut env: JNIEnv,
        _class: JClass,
        fd: jint,
        size: jint,
    ) -> jobject {
        let none = std::ptr::null_mut();
        if size <= 0 {
            return none;
        }
        let len = size as usize;
        // Safety: plain system calls; the mapping is new memory of our own.
        unsafe {
            let seals = libc::fcntl(fd, libc::F_GET_SEALS);
            let mut st: libc::stat = std::mem::zeroed();
            if seals < 0
                || seals & libc::F_SEAL_SHRINK == 0
                || libc::fstat(fd, &mut st) != 0
                || st.st_size < i64::from(size)
            {
                return none;
            }
            let at = libc::mmap(none.cast(), len, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, fd, 0);
            if at == libc::MAP_FAILED {
                return none;
            }
            match env.new_direct_byte_buffer(at.cast(), len) {
                Ok(b) => b.into_raw(),
                Err(_) => {
                    libc::munmap(at, len);
                    none
                }
            }
        }
    }

    /// Undo `nativeCameraMap`. Nobody may use `map` or a slice of it after.
    #[no_mangle]
    pub extern "system" fn Java_me_phie_tawc_compositor_NativeBridge_nativeCameraUnmap(
        env: JNIEnv,
        _class: JClass,
        map: JByteBuffer,
    ) {
        if let Some((at, len)) = memory(&env, &map) {
            // Safety: exactly what nativeCameraMap mapped.
            unsafe { libc::munmap(at.cast(), len) };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Plane {
        data: Vec<u8>,
        row: usize,
        pixel: usize,
    }

    /// Any bytes, as long as neighbours differ.
    fn noise(len: usize, seed: u32) -> Vec<u8> {
        let mut s = seed;
        let next = |_| {
            s = s.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (s >> 24) as u8
        };
        (0..len).map(next).collect()
    }

    /// As short as a camera may make it: nothing after the last sample.
    fn plane(w: usize, h: usize, pixel: usize, pad: usize, seed: u32) -> Plane {
        let row = w * pixel + pad;
        Plane { data: noise(row * (h - 1) + (w - 1) * pixel + 1, seed), row, pixel }
    }

    /// The conversion up to 1.49.0 (`YuvGather.kt`), line by line: its
    /// tables as a plan, and the frame it made from them.
    fn old(sw: usize, sh: usize, p: [&Plane; 3], r: i32, ow: usize, oh: usize) -> (Vec<i32>, Vec<u8>) {
        let (uw, uh) = if r % 180 == 0 { (sw, sh) } else { (sh, sw) };
        let (owf, ohf, uwf, uhf) = (ow as f64, oh as f64, uw as f64, uh as f64);
        let even = |v: f64, top: usize| (v.round() as usize & !1).clamp(2, top);
        let (vx, vy, vw, vh, wx, wy, ww, wh) = if (uw >= uh) != (ow >= oh) {
            let s = (owf / uwf).min(ohf / uhf);
            let (vw, vh) = (even(uwf * s, ow), even(uhf * s, oh));
            ((ow - vw) / 2 & !1, (oh - vh) / 2 & !1, vw, vh, 0.0, 0.0, uwf, uhf)
        } else {
            let s = (owf / uwf).max(ohf / uhf);
            let (ww, wh) = (owf / s, ohf / s);
            (0, 0, ow, oh, (uwf - ww) / 2.0, (uhf - wh) / 2.0, ww, wh)
        };
        let mut plan: Vec<i32> = [ow, oh, vx, vy, vw, vh].iter().map(|n| *n as i32).collect();
        let mut out = vec![0xaa; ow * oh * 3 / 2];
        let mut base = 0;
        for (i, p) in p.iter().enumerate() {
            let f = if i == 0 { 1 } else { 2 };
            let (sw, sh, uw, uh, vw, vh, vx, vy) = (sw / f, sh / f, uw / f, uh / f, vw / f, vh / f, vx / f, vy / f);
            let (ow, oh) = (ow / f, oh / f);
            let ff = f as f64;
            let at = |i: usize, n: usize, w0: f64, wl: f64, lim: usize| {
                ((w0 / ff + (i as f64 + 0.5) * (wl / ff) / n as f64) as i64).clamp(0, lim as i64 - 1) as usize
            };
            let row = |yy: usize| {
                let uy = at(yy, vh, wy, wh, uh);
                match r {
                    0 => uy * p.row,
                    90 => uy * p.pixel,
                    180 => (sh - 1 - uy) * p.row,
                    _ => (sw - 1 - uy) * p.pixel,
                }
            };
            let col = |xx: usize| {
                let ux = at(xx, vw, wx, ww, uw);
                match r {
                    0 => ux * p.pixel,
                    90 => (sh - 1 - ux) * p.row,
                    180 => (sw - 1 - ux) * p.pixel,
                    _ => ux * p.row,
                }
            };
            let (rows, cols): (Vec<_>, Vec<_>) = ((0..vh).map(row).collect(), (0..vw).map(col).collect());
            for y in 0..oh {
                for x in 0..ow {
                    let covered = (vx..vx + vw).contains(&x) && (vy..vy + vh).contains(&y);
                    let bar = if i == 0 { 16 } else { 128 };
                    out[base + y * ow + x] = if covered { p.data[rows[y - vy] + cols[x - vx]] } else { bar };
                }
            }
            base += ow * oh;
            if i < 2 {
                plan.extend(rows.iter().chain(&cols).map(|n| *n as i32));
            }
        }
        (plan, out)
    }

    /// Bytes past the frame stay as they are.
    fn check(sw: usize, sh: usize, p: [&Plane; 3], r: i32, ow: usize, oh: usize, what: &str) {
        let (plan, want) = old(sw, sh, p, r, ow, oh);
        let mut got = vec![0x55; want.len() + 7];
        assert!(convert(&plan, &p[0].data, &p[1].data, &p[2].data, &mut got), "refused {what}");
        assert!(got[..want.len()] == want[..], "differs: {what}");
        assert!(got[want.len()..].iter().all(|b| *b == 0x55), "wrote past the frame: {what}");
    }

    #[test]
    fn same_picture_as_the_old_conversion() {
        let sources = [(2, 2), (8, 4), (34, 18), (64, 48), (66, 130), (176, 144), (320, 180)];
        let frames = [(2, 2), (8, 4), (4, 8), (34, 18), (64, 48), (48, 64), (66, 130), (130, 66), (320, 180), (322, 242)];
        for (sw, sh) in sources {
            for pixel in [1, 2, 3] {
                for pad in [0, 1, 13, 64] {
                    let y = plane(sw, sh, if pixel == 3 { 2 } else { 1 }, pad, 1);
                    let u = plane(sw / 2, sh / 2, pixel, pad, 2);
                    let v = plane(sw / 2, sh / 2, pixel, pad, 3);
                    for r in [0, 90, 180, 270] {
                        for (ow, oh) in frames.into_iter().chain([(sw, sh), (sh, sw)]) {
                            let what = format!("{sw}x{sh} pixel {pixel} pad {pad} turn {r} to {ow}x{oh}");
                            check(sw, sh, [&y, &u, &v], r, ow, oh, &what);
                        }
                    }
                }
            }
        }
    }

    /// NV12 and NV21 as cameras hand them out: U and V in one block, each
    /// plane one byte short of it. The sizes offered to Linux.
    #[test]
    fn interleaved_chroma_at_call_sizes() {
        for (sw, sh, row) in [(1280, 720, 1280), (1280, 720, 1344), (640, 480, 641), (1920, 1080, 2048)] {
            let y = Plane { data: noise(row * sh, 1), row, pixel: 1 };
            let block = noise(row * (sh / 2), 2);
            let first = Plane { data: block[..block.len() - 1].to_vec(), row, pixel: 2 };
            let second = Plane { data: block[1..].to_vec(), row, pixel: 2 };
            for (u, v) in [(&first, &second), (&second, &first)] {
                for r in [0, 90, 180, 270] {
                    for (ow, oh) in [(1280, 720), (640, 480), (1920, 1080), (640, 360), (320, 240)] {
                        check(sw, sh, [&y, u, v], r, ow, oh, &format!("{sw}x{sh} turn {r} to {ow}x{oh}"));
                    }
                }
            }
        }
    }

    /// The same numbers as in YuvGatherTest.kt, "the plan native code gets":
    /// both sides read a plan the same way.
    #[test]
    fn plan_from_kotlin() {
        let plan = [8, 4, 2, 0, 2, 4, 1, 3, 5, 7, 20, 0, 2, 6, 0];
        let y: Vec<u8> = (0..38).collect();
        let c: Vec<u8> = (100..115).collect();
        let mut out = [0; 48];
        assert!(convert(&plan, &y, &c, &c, &mut out));
        #[rustfmt::skip]
        assert_eq!(out, [
            16, 16, 21, 1, 16, 16, 16, 16,
            16, 16, 23, 3, 16, 16, 16, 16,
            16, 16, 25, 5, 16, 16, 16, 16,
            16, 16, 27, 7, 16, 16, 16, 16,
            128, 102, 128, 128, 128, 106, 128, 128,
            128, 102, 128, 128, 128, 106, 128, 128,
        ]);
    }

    #[test]
    fn refuses_what_does_not_fit() {
        let (y, c) = (plane(8, 4, 1, 0, 1), plane(4, 2, 2, 0, 2));
        let (plan, want) = old(8, 4, [&y, &c, &c], 180, 8, 4);
        let mut out = vec![0; want.len()];
        let mut run = |plan: &[i32], y: &[u8], c: &[u8], len: usize| convert(plan, y, c, c, &mut out[..len]);
        assert!(run(&plan, &y.data, &c.data, want.len()));
        assert!(!run(&plan, &y.data[1..], &c.data, want.len()));
        assert!(!run(&plan, &y.data, &c.data[1..], want.len()));
        assert!(!run(&plan, &y.data, &c.data, want.len() - 1));
        assert!(!run(&plan[..plan.len() - 1], &y.data, &c.data, want.len()));
        assert!(!run(&[], &y.data, &c.data, want.len()));
        for (at, bad) in [(0, 6), (0, -8), (2, 2), (4, 0), (5, 3), (HEAD, -40), (HEAD, i32::MAX)] {
            let mut p = plan.clone();
            p[at] = bad;
            assert!(!run(&p, &y.data, &c.data, want.len()), "took {bad} at {at}");
        }
    }

    /// `cargo`-less timing: `t --ignored --nocapture` on an -O build.
    #[test]
    #[ignore]
    fn timing() {
        let (sw, sh) = (1280, 720);
        let y = Plane { data: noise(sw * sh, 1), row: sw, pixel: 1 };
        let block = noise(sw * sh / 2, 2);
        let v = Plane { data: block[..block.len() - 1].to_vec(), row: sw, pixel: 2 };
        let u = Plane { data: block[1..].to_vec(), row: sw, pixel: 2 };
        for (r, ow, oh) in [(0, 1280, 720), (180, 1280, 720), (90, 1280, 720), (270, 1280, 720), (0, 640, 480), (90, 720, 1280)] {
            let (plan, mut out) = old(sw, sh, [&y, &u, &v], r, ow, oh);
            let t = std::time::Instant::now();
            for _ in 0..200 {
                assert!(convert(&plan, &y.data, &u.data, &v.data, &mut out));
            }
            println!("turn {r} to {ow}x{oh}: {:.3} ms", t.elapsed().as_secs_f64() * 5.0);
        }
    }
}
