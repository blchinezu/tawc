//! When within a refresh TAWC does what while something moves
//! (notes/rendering.md "Frame clock"): how long to wait for the finger's
//! move, when to draw, when an app frame that waits in the queue is one
//! too many, and when a window is still. Times are `CLOCK_MONOTONIC`
//! nanoseconds. Std only: `scripts/test-compositor-units.sh`.

const MS: i64 = 1_000_000;

/// Which of the last 32 refreshes drew something, newest in bit 0.
#[derive(Default)]
pub struct Motion {
    drawn: u32,
    last_ns: i64,
}

impl Motion {
    /// The refresh at `time_ns` is over.
    pub fn refresh(&mut self, time_ns: i64, period_ns: i64, drew: bool) {
        let passed = refreshes(time_ns - self.last_ns, period_ns);
        self.drawn = if passed >= 32 { 0 } else { self.drawn << passed };
        self.drawn |= drew as u32;
        self.last_ns = time_ns;
    }

    /// Something moves at the display's full rate. A video doesn't, nor
    /// does the start of a movement.
    pub fn steady(&self) -> bool {
        self.drawn.count_ones() >= 26
    }
}

fn refreshes(ns: i64, period_ns: i64) -> i64 {
    let period_ns = period_ns.max(1);
    (ns + period_ns / 2) / period_ns
}

/// The slowest of the last 64 to 128 draws.
#[derive(Default)]
pub struct DrawCost {
    worst_ns: [i64; 2],
    count: u32,
}

impl DrawCost {
    pub fn drew(&mut self, ns: i64) {
        self.worst_ns[0] = self.worst_ns[0].max(ns);
        self.count += 1;
        if self.count == 64 {
            self.worst_ns = [0, self.worst_ns[0]];
            self.count = 0;
        }
    }

    pub fn worst_ns(&self) -> i64 {
        self.worst_ns[0].max(self.worst_ns[1])
    }
}

/// Android's deadlines for a refresh's picture; 0 when it doesn't say.
#[derive(Clone, Copy, Default)]
pub struct Deadlines {
    /// For the first refresh the picture could still make.
    pub earliest_ns: i64,
    /// For the one Android plans for it.
    pub planned_ns: i64,
}

/// The GPU's share after the swap, and room for error.
const AFTER_SWAP_NS: i64 = 5 * MS / 2;
/// Not worth a timer.
const MIN_DELAY_NS: i64 = MS;

/// When to draw the refresh that began at `vsync_ns`, or `None` for now.
/// The picture is taken by Android a fixed time later anyway, so drawing
/// close to that gives the app's frame longer to arrive.
pub fn draw_at(vsync_ns: i64, now_ns: i64, period_ns: i64, deadlines: Deadlines, cost_ns: i64) -> Option<i64> {
    let need = cost_ns + AFTER_SWAP_NS;
    // Where TAWC makes the earlier refresh, it must keep making it.
    let deadline = if now_ns + need <= deadlines.earliest_ns { deadlines.earliest_ns } else { deadlines.planned_ns };
    let at = (deadline - need).min(vsync_ns + period_ns / 2);
    (deadline > 0 && at - now_ns >= MIN_DELAY_NS).then_some(at)
}

/// The finger's move of a refresh comes from Android's UI thread, which
/// wakes with TAWC at the same vsync. Waiting for it lets a program that
/// draws on its frame callback use this refresh's position.
#[derive(Default)]
pub struct TouchWait {
    fingers: u32,
    last_move_ns: i64,
    /// Waits in a row that ended without a move.
    missed: u32,
    /// Android is late with them: don't wait until then.
    pause_until_ns: i64,
}

const TOUCH_WAIT_NS: i64 = 6 * MS / 5;

impl TouchWait {
    pub fn down(&mut self) {
        self.fingers += 1;
        self.last_move_ns = 0;
    }

    pub fn up(&mut self) {
        self.fingers = self.fingers.saturating_sub(1);
    }

    pub fn moved(&mut self, now_ns: i64) {
        self.last_move_ns = now_ns;
        self.missed = 0;
    }

    /// How long the refresh that began at `vsync_ns` waits for its move.
    pub fn until(&self, vsync_ns: i64, now_ns: i64, period_ns: i64) -> Option<i64> {
        let until = vsync_ns + TOUCH_WAIT_NS;
        let moving = self.fingers > 0 && vsync_ns - self.last_move_ns < period_ns * 5 / 2;
        let came = self.last_move_ns >= vsync_ns;
        (moving && !came && now_ns < until && now_ns >= self.pause_until_ns).then_some(until)
    }

    /// The wait is over and nothing came.
    pub fn in_vain(&mut self, now_ns: i64) {
        self.missed += 1;
        if self.missed >= 4 {
            self.missed = 0;
            self.pause_until_ns = now_ns + 1000 * MS;
        }
    }
}

/// One surface's queue (frame_queue.rs): whether the frame that waits
/// behind the one to be drawn was ever needed. An app frame that came
/// late once leaves the queue one frame deeper, and so everything after it
/// one refresh later on screen, for as long as the motion lasts.
pub struct Surplus {
    /// Draws in a row with the next frame ready well ahead.
    early: u32,
    /// How many of those it takes.
    need: u32,
    /// Shortened, and no refresh went without a new frame since.
    short: bool,
    shown: u32,
}

/// The waiting frame must have been ready this long before the draw.
const EARLY_NS: i64 = 5 * MS / 2;
const NEED: u32 = 40;
const MAX_NEED: u32 = 40 << 7;
/// Frames shown on time after which a short queue has proven itself.
const PROVEN: u32 = 1200;

impl Default for Surplus {
    fn default() -> Self {
        Self { early: 0, need: NEED, short: false, shown: 0 }
    }
}

impl Surplus {
    /// About to draw, with the next frame ready since `next_ready_ns` if
    /// one waits. True: show that one instead, and go on one shorter.
    pub fn drop_one(&mut self, now_ns: i64, next_ready_ns: Option<i64>) -> bool {
        match next_ready_ns {
            Some(ready) if now_ns - ready >= EARLY_NS => self.early += 1,
            _ => self.early = 0,
        }
        if self.early < self.need {
            return false;
        }
        (self.early, self.short, self.shown) = (0, true, 0);
        true
    }

    /// A new frame was drawn, `gap` refreshes after the one before.
    pub fn shown(&mut self, gap: i64) {
        if !self.short {
            return;
        }
        match gap {
            ..=1 => {
                self.shown += 1;
                if self.shown >= PROVEN {
                    self.need = NEED;
                }
            }
            // The longer queue would have covered that one.
            2..=4 => (self.short, self.need) = (false, (self.need * 2).min(MAX_NEED)),
            // The motion had ended.
            _ => self.short = false,
        }
    }
}

/// Whether a window is still, so that the display may slow down: no input
/// and nothing moving for a second. Frames further apart than
/// [`SLOW_NS`] (a blinking caret, a clock) are not motion.
#[derive(Default)]
pub struct Rest {
    still: bool,
    last_active_ns: i64,
    last_drawn_ns: i64,
    /// Frames in a row that came alone.
    alone: u32,
}

const REST_NS: i64 = 1000 * MS;
const SLOW_NS: i64 = 100 * MS;

impl Rest {
    /// Touch, pointer or key. True: it was still.
    pub fn input(&mut self, now_ns: i64) -> bool {
        self.last_active_ns = now_ns;
        std::mem::take(&mut self.still)
    }

    /// A frame was drawn. True: it was still, and may no longer be.
    pub fn drew(&mut self, now_ns: i64) -> bool {
        let gap = now_ns - std::mem::replace(&mut self.last_drawn_ns, now_ns);
        if gap < SLOW_NS {
            self.alone = 0;
            return self.input(now_ns);
        }
        // Perhaps the first of a movement: that gets the full rate at once.
        // After two that weren't, the next has to be followed by another.
        self.alone += 1;
        self.still && self.alone <= 2 && self.input(now_ns)
    }

    /// `Ok(true)`: it has just become still. `Err`: look again then.
    pub fn check(&mut self, now_ns: i64) -> Result<bool, i64> {
        if self.still {
            return Ok(false);
        }
        if self.last_active_ns == 0 {
            self.last_active_ns = now_ns;
        }
        let at = self.last_active_ns + REST_NS;
        if now_ns < at {
            return Err(at);
        }
        self.still = true;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const P: i64 = 8_333_333;

    #[test]
    fn motion_is_steady_after_a_while_and_survives_a_miss() {
        let mut m = Motion::default();
        for i in 0..25 {
            m.refresh(i * P, P, true);
        }
        assert!(!m.steady());
        for i in 25..60 {
            m.refresh(i * P, P, i != 40);
        }
        assert!(m.steady());
        m.refresh(100 * P, P, true);
        assert!(!m.steady());
    }

    #[test]
    fn video_is_not_steady_motion() {
        let mut m = Motion::default();
        for i in 0..200 {
            m.refresh(i * 2 * P, P, true);
        }
        assert!(!m.steady());
    }

    #[test]
    fn cost_forgets_an_old_peak() {
        let mut c = DrawCost::default();
        c.drew(9 * MS);
        for _ in 0..62 {
            c.drew(MS);
        }
        assert_eq!(c.worst_ns(), 9 * MS);
        for _ in 0..70 {
            c.drew(MS);
        }
        assert_eq!(c.worst_ns(), MS);
    }

    /// The tablet: planned deadline 11.6 ms after the vsync, the earlier
    /// one a refresh before that.
    fn tablet() -> Deadlines {
        Deadlines { earliest_ns: 100 * MS + 3_300_000, planned_ns: 100 * MS + 11_600_000 }
    }

    #[test]
    fn draws_late_but_never_past_half_a_refresh() {
        let at = draw_at(100 * MS, 100 * MS + 200_000, P, tablet(), 4 * MS).unwrap();
        assert_eq!(at, 100 * MS + P / 2);
        // A slow draw starts earlier, a very slow one at once.
        let at = draw_at(100 * MS, 100 * MS + 200_000, P, tablet(), 6 * MS).unwrap();
        assert_eq!(at, 100 * MS + 3_100_000);
        assert_eq!(draw_at(100 * MS, 100 * MS + 200_000, P, tablet(), 9 * MS), None);
    }

    #[test]
    fn keeps_the_earlier_refresh_where_it_is_made() {
        let quick = Deadlines { earliest_ns: 100 * MS + 6 * MS, planned_ns: 100 * MS + 14 * MS };
        let at = draw_at(100 * MS, 100 * MS + 100_000, P, quick, 3 * MS / 2).unwrap();
        assert_eq!(at, 100 * MS + 2 * MS);
    }

    #[test]
    fn draws_at_once_without_a_deadline() {
        assert_eq!(draw_at(100 * MS, 100 * MS, P, Deadlines::default(), MS), None);
    }

    #[test]
    fn waits_only_for_a_moving_finger() {
        let mut t = TouchWait::default();
        let v = 1000 * MS;
        assert_eq!(t.until(v, v, P), None);
        t.down();
        assert_eq!(t.until(v, v, P), None);
        t.moved(v - 7 * MS);
        assert_eq!(t.until(v, v, P), Some(v + TOUCH_WAIT_NS));
        // It is there already, the refresh is too old, the finger rests.
        t.moved(v + 1);
        assert_eq!(t.until(v, v + 2, P), None);
        t.moved(v - 7 * MS);
        assert_eq!(t.until(v, v + 2 * MS, P), None);
        t.moved(v - 30 * MS);
        assert_eq!(t.until(v, v, P), None);
        t.moved(v - 7 * MS);
        t.up();
        assert_eq!(t.until(v, v, P), None);
    }

    #[test]
    fn stops_waiting_when_moves_come_late() {
        let mut t = TouchWait::default();
        t.down();
        let v = 1000 * MS;
        for i in 0..4 {
            t.last_move_ns = v + i * P - 5 * MS;
            assert!(t.until(v + i * P, v + i * P, P).is_some());
            t.in_vain(v + i * P + TOUCH_WAIT_NS);
        }
        t.moved(v + 4 * P - 5 * MS);
        assert_eq!(t.until(v + 4 * P, v + 4 * P, P), None);
        let later = v + 200 * P;
        t.moved(later - 5 * MS);
        assert!(t.until(later, later, P).is_some());
    }

    #[test]
    fn drops_one_only_when_the_next_was_always_early() {
        let mut s = Surplus::default();
        for i in 0..200 {
            // Just in time every tenth refresh: it is needed.
            let ready = if i % 10 == 0 { MS } else { 5 * MS };
            assert!(!s.drop_one(1000 * MS, Some(1000 * MS - ready)));
        }
        let dropped = (0..60).filter(|_| s.drop_one(1000 * MS, Some(995 * MS))).count();
        assert_eq!(dropped, 1);
        assert!(!s.drop_one(1000 * MS, None));
    }

    #[test]
    fn a_short_queue_that_ran_dry_waits_longer_next_time() {
        let mut s = Surplus::default();
        let until_dropped = |s: &mut Surplus| (1..).find(|_| s.drop_one(1000 * MS, Some(995 * MS))).unwrap();
        assert_eq!(until_dropped(&mut s), NEED);
        s.shown(1);
        s.shown(2);
        assert_eq!(until_dropped(&mut s), 2 * NEED);
        // The end of the motion says nothing about the queue.
        s.shown(20);
        assert_eq!(until_dropped(&mut s), 2 * NEED);
        for _ in 0..PROVEN {
            s.shown(1);
        }
        assert_eq!(until_dropped(&mut s), NEED);
        for _ in 0..20 {
            s.shown(2);
            until_dropped(&mut s);
        }
        assert_eq!(s.need, MAX_NEED);
    }

    #[test]
    fn video_and_input_keep_a_window_awake() {
        let mut r = Rest::default();
        let mut now = 5000 * MS;
        assert!(r.check(now).is_err());
        for _ in 0..100 {
            now += 42 * MS;
            r.drew(now);
            assert!(r.check(now).is_err());
        }
        now += 999 * MS;
        r.input(now);
        assert_eq!(r.check(now + 999 * MS), Err(now + 1000 * MS));
        assert_eq!(r.check(now + 1000 * MS), Ok(true));
        assert_eq!(r.check(now + 1001 * MS), Ok(false));
        assert!(r.input(now + 1002 * MS));
        assert!(!r.input(now + 1003 * MS));
    }

    #[test]
    fn a_blinking_caret_lets_it_rest() {
        let mut r = Rest::default();
        let mut now = 5000 * MS;
        r.input(now);
        let mut woken = 0;
        let mut still = 0;
        for i in 0..200 {
            now += 100 * MS;
            if i % 5 == 0 {
                woken += r.drew(now) as u32;
            }
            still += (r.check(now) == Ok(true)) as u32;
        }
        assert!(woken <= 2 && still <= 3, "woken {woken}, still {still}");
        assert!(r.still);
        // A movement: the second frame wakes it.
        assert!(!r.drew(now + 300 * MS));
        assert!(r.drew(now + 316 * MS));
    }

    #[test]
    fn a_movement_in_a_still_window_wakes_it_at_once() {
        let mut r = Rest::default();
        r.input(MS);
        r.drew(2 * MS);
        r.drew(10 * MS);
        assert_eq!(r.check(3000 * MS), Ok(true));
        assert!(r.drew(4000 * MS));
    }
}
