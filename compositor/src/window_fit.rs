//! Size math for windows that fill their host. Plain std so it is
//! host-testable: `rustc --edition 2021 --test compositor/src/window_fit.rs`.

/// A minimum size grows a window to at most this many times its host;
/// past that it is letterboxed.
const MAX_GROW: i64 = 4;

/// The size to configure for a window filling a `host`-sized area that
/// can't go below `min` (0: no limit on that axis). That is `host`, or,
/// when `min` doesn't fit, the host's shape grown until it does, which
/// [`fit_scale`] then scales down to fill the host without bars. Firefox,
/// for one, is never narrower than 450 px.
pub fn fill_size(host: (i32, i32), min: (i32, i32)) -> (i32, i32) {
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
pub fn dialog_size(host: (i32, i32), natural: (i32, i32), min: (i32, i32)) -> Option<(i32, i32)> {
    if host.0 <= 0 || host.1 <= 0 || (natural.0 <= host.0 && natural.1 <= host.1) {
        return None;
    }
    if min.0 > host.0 || min.1 > host.1 {
        return Some(fill_size(host, min));
    }
    Some((natural.0.min(host.0), natural.1.min(host.1)))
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
