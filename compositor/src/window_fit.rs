//! Size math for windows that fill their host. Plain std so it is
//! host-testable: `rustc --edition 2021 --test compositor/src/window_fit.rs`.

/// A minimum size grows a window to at most this many times its host;
/// past that it is letterboxed.
const MAX_GROW: i64 = 4;

/// What a host has for its windows: `w` by `h`, and `full_h` high without
/// the on-screen keyboard. The keyboard never changes a window's scale: one
/// that can't get that low is moved up instead ([`pan`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Area {
    pub w: i32,
    pub h: i32,
    pub full_h: i32,
}

impl From<(i32, i32)> for Area {
    fn from((w, h): (i32, i32)) -> Self {
        Self { w, h, full_h: h }
    }
}

impl Area {
    pub fn keyboard(self) -> bool {
        self.h < self.full_h
    }
}

/// The size to configure for a window filling `area` that can't go below
/// `min` (0: no limit on that axis). That is the area, or, when `min`
/// doesn't fit without the keyboard either, the area's shape grown until it
/// does, which [`fit_scale`] then scales down to fill the host without bars.
/// Firefox, for one, is never narrower than 450 px.
pub fn fill_size(area: impl Into<Area>, min: (i32, i32)) -> (i32, i32) {
    let area = area.into();
    let full = grown((area.w, area.full_h), min);
    if !area.keyboard() || area.w <= 0 {
        return full;
    }
    // As much of `full` as stays visible at its scale, rounded up.
    let (w, h, full_w) = (area.w as i64, area.h as i64, full.0 as i64);
    let visible = ((h * full_w + w - 1) / w) as i32;
    (full.0, visible.max(min.1).min(full.1))
}

/// `host`'s shape, grown until `min` fits.
fn grown(host: (i32, i32), min: (i32, i32)) -> (i32, i32) {
    let (w, h) = (host.0 as i64, host.1 as i64);
    let (mw, mh) = (min.0 as i64, min.1 as i64);
    if w <= 0 || h <= 0 || (mw <= w && mh <= h) {
        return host;
    }
    // Grow by the larger of mw / w and mh / h, rounding the other side up.
    let (gw, gh) = if mw * h >= mh * w {
        (mw, (h * mw + w - 1) / w)
    } else {
        ((w * mh + h - 1) / h, mh)
    };
    if gw > w * MAX_GROW || gh > h * MAX_GROW {
        return ((w * MAX_GROW) as i32, (h * MAX_GROW) as i32);
    }
    (gw as i32, gh as i32)
}

/// The size to configure for a dialog whose natural size is `natural`,
/// or `None` while it fits `host` and keeps it. A dialog that overflows
/// would be scaled down whole (GTK3's file chooser opens at about 800x600,
/// half size on a portrait phone), so each overflowing side is clamped to
/// the host. A `min` that can't fit gets the host's shape grown, like
/// [`fill_size`].
pub fn dialog_size(area: impl Into<Area>, natural: (i32, i32), min: (i32, i32)) -> Option<(i32, i32)> {
    let area = area.into();
    if area.w <= 0 || area.h <= 0 {
        return None;
    }
    if min.0 > area.w || min.1 > area.full_h {
        return (natural.0 > area.w || natural.1 > area.h).then(|| fill_size(area, min));
    }
    let size = (natural.0.min(area.w), natural.1.min(area.h.max(min.1)));
    (size != natural).then_some(size)
}

/// Scale that fits a window of size `g` into `host`, never up, keeping
/// its shape. A window within a pixel of the host's shape, as
/// [`fill_size`] makes them, covers the host instead: cropping under a
/// pixel beats a hairline bar.
pub fn fit_scale(g: (f64, f64), host: (f64, f64)) -> f64 {
    let (sx, sy) = (host.0 / g.0, host.1 / g.1);
    let cover = sx.max(sy).min(1.0);
    if g.0 * cover - host.0 < 1.0 && g.1 * cover - host.1 < 1.0 {
        cover
    } else {
        sx.min(sy).min(1.0)
    }
}

/// Kept free above and below the text cursor, when there is room.
const CARET_MARGIN: f64 = 24.0;

/// How far to move up a window `window_h` high, now moved up by `pan`, so
/// that `caret` (its top and bottom) is in the `area_h` above the keyboard.
/// It moves no further than needed, and never past its own bottom.
pub fn pan(pan: f64, area_h: f64, window_h: f64, caret: Option<(f64, f64)>) -> f64 {
    let room = (window_h - area_h).max(0.0);
    let Some((top, bottom)) = caret else {
        return pan.clamp(0.0, room);
    };
    let margin = ((area_h - (bottom - top)) / 2.0).clamp(0.0, CARET_MARGIN);
    pan.max(bottom + margin - area_h).min(top - margin).clamp(0.0, room)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fitting_minimum_keeps_host() {
        assert_eq!(fill_size((800, 600), (450, 120)), (800, 600));
        assert_eq!(fill_size((800, 600), (0, 0)), (800, 600));
        assert_eq!(fill_size((800, 600), (800, 600)), (800, 600));
    }

    #[test]
    fn too_wide_grows_in_host_shape() {
        assert_eq!(fill_size((365, 800), (450, 120)), (450, 987));
        assert_eq!(fill_size((365, 800), (450, 0)), (450, 987));
    }

    #[test]
    fn too_tall_grows_in_host_shape() {
        assert_eq!(fill_size((800, 300), (400, 450)), (1200, 450));
        assert_eq!(fill_size((800, 300), (0, 450)), (1200, 450));
    }

    #[test]
    fn both_too_big_takes_the_larger_factor() {
        // 500 / 300 beats 600 / 400.
        assert_eq!(fill_size((300, 400), (500, 600)), (500, 667));
    }

    #[test]
    fn growth_is_capped() {
        assert_eq!(fill_size((100, 100), (1000, 10)), (400, 400));
    }

    #[test]
    fn no_host_size_passes_through() {
        assert_eq!(fill_size((0, 0), (450, 120)), (0, 0));
    }

    #[test]
    fn grown_window_covers_host() {
        for (host, min) in [((365, 800), (450, 120)), ((800, 300), (400, 450)), ((301, 777), (512, 0))] {
            let g = fill_size(host, min);
            let (g, hs) = ((g.0 as f64, g.1 as f64), (host.0 as f64, host.1 as f64));
            let s = fit_scale(g, hs);
            assert!(g.0 * s >= hs.0 - 1e-9 && g.0 * s - hs.0 < 1.0, "{host:?} {min:?}");
            assert!(g.1 * s >= hs.1 - 1e-9 && g.1 * s - hs.1 < 1.0, "{host:?} {min:?}");
        }
    }

    /// Zen on a tablet and a phone held sideways, and Firefox in a narrow
    /// pop-up window.
    #[test]
    fn the_keyboard_keeps_the_scale() {
        for (area, min, size, scale) in [
            (Area { w: 1280, h: 380, full_h: 718 }, (450, 495), (1280, 495), 1.0),
            (Area { w: 1100, h: 240, full_h: 516 }, (450, 495), (1100, 495), 1.0),
            (Area { w: 1280, h: 380, full_h: 718 }, (450, 120), (1280, 380), 1.0),
            (Area { w: 365, h: 400, full_h: 800 }, (450, 120), (450, 494), 365.0 / 450.0),
            // Doesn't fit without the keyboard either: as before it came.
            (Area { w: 800, h: 100, full_h: 300 }, (400, 450), (1200, 450), 800.0 / 1200.0),
        ] {
            let full = (area.w as f64, area.full_h as f64);
            assert_eq!(fill_size(area, min), size);
            assert_eq!(fit_scale((size.0 as f64, size.1 as f64), full), scale);
            let without = fill_size((area.w, area.full_h), min);
            let before = fit_scale((without.0 as f64, without.1 as f64), full);
            assert!((before - scale).abs() < 0.002, "{before} {scale}");
        }
    }

    #[test]
    fn a_dialog_above_the_keyboard() {
        let area = Area { w: 1280, h: 380, full_h: 718 };
        assert_eq!(dialog_size(area, (500, 600), (300, 200)), Some((500, 380)));
        assert_eq!(dialog_size(area, (500, 600), (300, 450)), Some((500, 450)));
        assert_eq!(dialog_size(area, (500, 450), (300, 450)), None);
        assert_eq!(dialog_size(area, (500, 300), (300, 200)), None);
        assert_eq!(dialog_size(area, (500, 900), (300, 800)), Some((1427, 800)));
    }

    #[test]
    fn the_window_moves_up_to_the_caret() {
        // Visible already, with room around it.
        assert_eq!(pan(0.0, 380.0, 495.0, Some((100.0, 120.0))), 0.0);
        // Under the keyboard: up to its bottom and the margin.
        assert_eq!(pan(0.0, 380.0, 495.0, Some((400.0, 420.0))), 64.0);
        assert_eq!(pan(0.0, 380.0, 495.0, Some((470.0, 490.0))), 115.0);
        // Back down no further than needed.
        assert_eq!(pan(115.0, 380.0, 495.0, Some((130.0, 150.0))), 106.0);
        assert_eq!(pan(115.0, 380.0, 495.0, Some((300.0, 320.0))), 115.0);
        // Nothing known: stays, within the window.
        assert_eq!(pan(200.0, 380.0, 495.0, None), 115.0);
        assert_eq!(pan(50.0, 380.0, 300.0, None), 0.0);
        // Higher than the area: its top.
        assert_eq!(pan(0.0, 100.0, 495.0, Some((200.0, 350.0))), 200.0);
    }

    #[test]
    fn fitting_dialog_keeps_natural_size() {
        assert_eq!(dialog_size((412, 891), (300, 200), (0, 0)), None);
        assert_eq!(dialog_size((412, 891), (412, 891), (0, 0)), None);
        assert_eq!(dialog_size((0, 0), (800, 600), (0, 0)), None);
    }

    #[test]
    fn overflowing_dialog_is_clamped_per_side() {
        assert_eq!(dialog_size((412, 891), (800, 600), (0, 0)), Some((412, 600)));
        assert_eq!(dialog_size((891, 412), (800, 600), (300, 200)), Some((800, 412)));
        assert_eq!(dialog_size((412, 891), (900, 1000), (400, 0)), Some((412, 891)));
    }

    #[test]
    fn dialog_minimum_too_big_grows_in_host_shape() {
        assert_eq!(dialog_size((365, 800), (800, 600), (450, 120)), Some((450, 987)));
    }

    #[test]
    fn fit_matches_host_small_and_big() {
        assert_eq!(fit_scale((800.0, 600.0), (800.0, 600.0)), 1.0);
        assert_eq!(fit_scale((300.0, 200.0), (800.0, 600.0)), 1.0);
        assert_eq!(fit_scale((1000.0, 1000.0), (500.0, 800.0)), 0.5);
        assert_eq!(fit_scale((800.0, 601.0), (800.0, 600.0)), 600.0 / 601.0);
    }
}
