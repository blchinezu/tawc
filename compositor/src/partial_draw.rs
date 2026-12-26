//! Drawing only the part of a window's screen that changed
//! (notes/rendering.md "Partial drawing"). The back buffer still holds an
//! older frame: one `age` frames old lacks what the `age - 1` frames after
//! it and the new one changed. Plain std, tested on the host.

/// Pixels, origin at the top left: x, y, width, height.
pub type Area = [i32; 4];

/// More than Android's queue has buffers: 7 on the Lenovo tablet at 120 Hz.
const FRAMES: usize = 12;

/// Pixels around a change: where a scaled surface is smoothed, a pixel
/// changes with its neighbors.
const MARGIN: i32 = 4;

/// The smallest area with both.
pub fn join(a: Area, b: Area) -> Area {
    let (x, y) = (a[0].min(b[0]), a[1].min(b[1]));
    let (right, bottom) = ((a[0] + a[2]).max(b[0] + b[2]), (a[1] + a[3]).max(b[1] + b[3]));
    [x, y, right - x, bottom - y]
}

/// `area` with its margin, within a screen of `size`.
pub fn widen(area: Area, size: (i32, i32)) -> Area {
    let (x, y) = ((area[0] - MARGIN).max(0), (area[1] - MARGIN).max(0));
    let (right, bottom) = ((area[0] + area[2] + MARGIN).min(size.0), (area[1] + area[3] + MARGIN).min(size.1));
    [x, y, (right - x).max(0), (bottom - y).max(0)]
}

/// For EGL, which counts from the bottom.
pub fn from_bottom(area: Area, height: i32) -> Area {
    [area[0], height - area[1] - area[3], area[2], area[3]]
}

/// What the last frames changed, newest first.
#[derive(Default)]
pub struct History {
    frames: Vec<Area>,
}

impl History {
    /// What to draw into a buffer `age` frames old when `now` changed, or
    /// `None` for everything: the buffer holds nothing usable.
    pub fn missing(&self, age: i32, now: Area) -> Option<Area> {
        let before = self.frames.get(..usize::try_from(age).ok()?.checked_sub(1)?)?;
        Some(before.iter().fold(now, |all, frame| join(all, *frame)))
    }

    /// A frame that changed `now` was handed over.
    pub fn drawn(&mut self, now: Area) {
        self.frames.truncate(FRAMES - 1);
        self.frames.insert(0, now);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SCREEN: (i32, i32) = (1000, 1000);

    #[test]
    fn a_buffer_gets_all_it_missed() {
        let mut h = History::default();
        h.drawn([0, 0, 1000, 1000]);
        h.drawn([10, 10, 20, 20]);
        h.drawn([100, 50, 10, 10]);
        let now = [40, 40, 5, 5];
        assert_eq!(h.missing(1, now), Some(now));
        assert_eq!(h.missing(2, now), Some([40, 40, 70, 20]));
        assert_eq!(h.missing(3, now), Some([10, 10, 100, 50]));
        // Back to the frame that drew everything.
        assert_eq!(h.missing(4, now), Some([0, 0, 1000, 1000]));
        assert_eq!(h.missing(5, now), None);
    }

    #[test]
    fn everything_when_the_buffer_is_new_or_too_old() {
        let mut h = History::default();
        let now = [1, 1, 1, 1];
        assert_eq!(h.missing(0, now), None);
        assert_eq!(h.missing(-1, now), None);
        assert_eq!(h.missing(2, now), None);
        for _ in 0..20 {
            h.drawn(now);
        }
        assert_eq!(h.missing(FRAMES as i32 + 1, now), Some(now));
        assert_eq!(h.missing(FRAMES as i32 + 2, now), None);
    }

    #[test]
    fn areas() {
        assert_eq!(widen([0, 10, 1000, 20], SCREEN), [0, 6, 1000, 28]);
        assert_eq!(widen([990, 990, 10, 10], SCREEN), [986, 986, 14, 14]);
        assert_eq!(from_bottom([5, 10, 20, 30], 100), [5, 60, 20, 30]);
        assert_eq!(join([0, 0, 1, 1], [9, 9, 1, 1]), [0, 0, 10, 10]);
    }
}
