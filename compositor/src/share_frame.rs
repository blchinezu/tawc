//! Size, pixel and frame rate math for shared windows. Plain std so it is
//! host-testable: `rustc --edition 2021 --test compositor/src/share_frame.rs`.

/// The most pixels a shared picture has: 1920x1200. Call apps encode
/// about 1080p, and every frame is copied by the CPU twice.
const MAX_PIXELS: f64 = 1920.0 * 1200.0;

/// The stream's frame rate.
pub const MAX_FPS: i64 = 30;

/// The stream's next frame is due at the refresh `now_ns`.
pub fn due(last_ns: i64, now_ns: i64, period_ns: i64) -> bool {
    now_ns - last_ns >= 1_000_000_000 / MAX_FPS - period_ns / 2
}

/// When a watched window that isn't on screen gets its frame callbacks.
#[derive(Default)]
pub struct Turns {
    last_ns: i64,
}

impl Turns {
    /// Whether they go out at the refresh `now_ns`. `limited`: something
    /// else lets the window wait at this one. Its turn stays open then;
    /// counted as taken, the two could miss each other for good.
    pub fn take(&mut self, now_ns: i64, period_ns: i64, limited: bool) -> bool {
        let take = !limited && due(self.last_ns, now_ns, period_ns);
        if take {
            self.last_ns = now_ns;
        }
        take
    }
}

/// The stream size for a window of `host` physical pixels: its shape,
/// shrunk to [`MAX_PIXELS`], both sides even (video encoders want that).
pub fn stream_size(host: (i32, i32)) -> (i32, i32) {
    let (w, h) = (host.0.max(2) as f64, host.1.max(2) as f64);
    let scale = (MAX_PIXELS / (w * h)).sqrt().min(1.0);
    let even = |v: f64| ((v * scale / 2.0).round() as i32 * 2).max(2);
    (even(w), even(h))
}

/// Where a `host`-sized picture goes in a `stream`-sized one: scale and
/// top left corner. It fits whole, with bars while the two shapes differ
/// (the window was just resized and the stream still has the old size).
pub fn fit(host: (i32, i32), stream: (i32, i32)) -> (f64, (i32, i32)) {
    let (hw, hh) = (host.0.max(1) as f64, host.1.max(1) as f64);
    let (sw, sh) = (stream.0 as f64, stream.1 as f64);
    let scale = (sw / hw).min(sh / hh);
    let bar = |room: f64, used: f64| ((room - used) / 2.0).round().max(0.0) as i32;
    (scale, (bar(sw, hw * scale), bar(sh, hh * scale)))
}

/// Copy `height` rows of `width` 4-byte pixels as they are. The strides are
/// the bytes from one row to the next in `src` and `dst`.
pub fn copy_rows(src: &[u8], src_stride: usize, dst: &mut [u8], dst_stride: usize, width: usize, height: usize) {
    for (from, to) in src.chunks(src_stride).zip(dst.chunks_mut(dst_stride)).take(height) {
        to[..width * 4].copy_from_slice(&from[..width * 4]);
    }
}

/// [`copy_rows`] from RGBA to BGRx.
pub fn copy_to_bgrx(src: &[u8], src_stride: usize, dst: &mut [u8], dst_stride: usize, width: usize, height: usize) {
    for (from, to) in src.chunks(src_stride).zip(dst.chunks_mut(dst_stride)).take(height) {
        for (p, q) in from[..width * 4].chunks_exact(4).zip(to[..width * 4].chunks_exact_mut(4)) {
            let v = u32::from_le_bytes([p[0], p[1], p[2], p[3]]);
            let v = (v & 0xff00_ff00) | ((v >> 16) & 0xff) | ((v & 0xff) << 16);
            q.copy_from_slice(&v.to_le_bytes());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_second_limit_never_stops_the_callbacks() {
        // Refreshes of 120 and 60 Hz; the other limit lets every `n`th pass.
        for period in [8_333_333, 16_666_667] {
            for n in 1..=5 {
                for phase in 0..n {
                    let mut turns = Turns::default();
                    let sent = (1..=1200).filter(|i| turns.take(i * period, period, i % n != phase)).count() as f64;
                    let seconds = (1200 * period) as f64 / 1e9;
                    assert!(sent >= seconds * 11.0, "{sent} in {seconds} s, every {n}th from {phase}");
                    assert!(sent <= seconds * MAX_FPS as f64 + 1.0, "{sent} in {seconds} s, every {n}th from {phase}");
                }
            }
        }
    }

    #[test]
    fn small_windows_keep_their_size() {
        assert_eq!(stream_size((1280, 720)), (1280, 720));
        assert_eq!(stream_size((1081, 721)), (1082, 722));
        assert_eq!(stream_size((0, 0)), (2, 2));
    }

    #[test]
    fn big_windows_shrink_in_shape() {
        for host in [(2560, 1536), (1440, 3088), (3088, 1440), (1080, 2340)] {
            let (w, h) = stream_size(host);
            assert!(w % 2 == 0 && h % 2 == 0);
            assert!((w * h) as f64 <= MAX_PIXELS * 1.003, "{host:?} gave {w}x{h}");
            let (a, b) = (host.0 as f64 / host.1 as f64, w as f64 / h as f64);
            assert!((a / b - 1.0).abs() < 0.003, "{host:?} gave {w}x{h}");
        }
    }

    #[test]
    fn same_shape_fills_the_stream() {
        let host = (2560, 1536);
        let (scale, at) = fit(host, stream_size(host));
        assert_eq!(at, (0, 0));
        assert!((scale - stream_size(host).0 as f64 / 2560.0).abs() < 0.001);
    }

    #[test]
    fn other_shapes_get_bars() {
        // The on-screen keyboard took the lower half.
        assert_eq!(fit((1000, 500), (1000, 1000)), (1.0, (0, 250)));
        assert_eq!(fit((500, 1000), (1000, 1000)), (1.0, (250, 0)));
    }

    #[test]
    fn rows_keep_their_pixels_and_the_stride() {
        // The last row ends with its last pixel.
        let src = [1, 2, 3, 4, 5, 6, 7, 8, 99, 99, 99, 99, 9, 10, 11, 12, 13, 14, 15, 16];
        let mut dst = [0u8; 24];
        copy_rows(&src, 12, &mut dst, 16, 2, 2);
        assert_eq!(dst[..8], src[..8]);
        assert_eq!(dst[8..16], [0; 8]);
        assert_eq!(dst[16..24], src[12..20]);
    }

    #[test]
    fn pixels_swap_red_and_blue_and_keep_the_stride() {
        // Two pixels a row, one of padding in the source, two in the copy.
        let src = [1, 2, 3, 4, 5, 6, 7, 8, 99, 99, 99, 99, 9, 10, 11, 12, 13, 14, 15, 16];
        let mut dst = [0u8; 32];
        copy_to_bgrx(&src, 12, &mut dst, 16, 2, 2);
        assert_eq!(dst[..8], [3, 2, 1, 4, 7, 6, 5, 8]);
        assert_eq!(dst[8..16], [0; 8]);
        assert_eq!(dst[16..24], [11, 10, 9, 12, 15, 14, 13, 16]);
    }
}
