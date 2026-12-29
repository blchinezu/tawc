//! When within a refresh TAWC does what while something moves
//! (notes/rendering.md "Frame clock"): how long to wait for the finger's
//! move, when to draw, when an app frame that waits in the queue is one
//! too many, how fast the display has to be for a window, and when 60
//! frame callbacks per second are enough for it. Times are `CLOCK_MONOTONIC`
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

    /// A finger is on the screen.
    pub fn held(&self) -> bool {
        self.fingers > 0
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

/// Whether 60 frame callbacks per second are enough for a window: nobody
/// touches it, and all that changes is small (a spinner, a progress bar)
/// or nothing at all (a page that only asks for the next frame). A list
/// that still coasts, a page transition or a game change much more.
#[derive(Default)]
pub struct Tempo {
    calm: bool,
    /// When a callback last went out.
    sent_ns: i64,
    /// What happened since then.
    since_ns: i64,
    callbacks: u32,
    pictures: u32,
    large: bool,
}

/// How long to look before deciding, and so also how long after input.
const JUDGE_NS: i64 = 500 * MS;
const CALM_NS: i64 = 1000 * MS / 60;
/// More per second than a 60 Hz display would show.
const FAST: i64 = 70;
/// A small animation at 60, with room for a missed one.
const CALM: i64 = 50;
/// Fewer per second are a caret or a clock. Between those two it is likely
/// a video in a small box: 24 per second would look uneven at 60.
const FEW: i64 = 8;

impl Tempo {
    pub fn input(&mut self, now_ns: i64) {
        self.calm = false;
        self.restart(now_ns);
    }

    /// A picture was drawn in which `changed` of the window's `whole`
    /// pixels are new.
    pub fn drew(&mut self, now_ns: i64, changed: i64, whole: i64) {
        self.pictures += 1;
        if changed * 10 >= whole {
            if self.calm {
                self.input(now_ns);
            }
            self.large = true;
        }
    }

    /// Whether the window gets its frame callbacks at the refresh `time_ns`.
    pub fn send(&mut self, time_ns: i64, period_ns: i64) -> bool {
        let passed = time_ns - self.since_ns;
        if passed >= JUDGE_NS {
            let per_second = |n: u32| i64::from(n) * 1000 * MS / passed;
            let (callbacks, pictures) = (per_second(self.callbacks), per_second(self.pictures));
            let all = if self.calm { CALM } else { FAST };
            self.calm = !self.large && callbacks >= all && (pictures >= all || pictures < FEW);
            self.restart(time_ns);
        }
        // Only where that is every second refresh or fewer.
        let may_skip = self.calm && period_ns * 2 <= CALM_NS + MS;
        if may_skip && time_ns - self.sent_ns < CALM_NS - period_ns / 2 {
            return false;
        }
        self.sent_ns = time_ns;
        self.callbacks += 1;
        true
    }

    pub fn calm(&self) -> bool {
        self.calm
    }

    /// When to ask for the next refresh, so that the one in between, at
    /// which nothing would be sent, passes unnoticed.
    pub fn next_ns(&self, period_ns: i64) -> Option<i64> {
        (self.calm && period_ns * 2 <= CALM_NS + MS).then_some(self.sent_ns + period_ns * 5 / 4)
    }

    fn restart(&mut self, now_ns: i64) {
        (self.since_ns, self.callbacks, self.pictures, self.large) = (now_ns, 0, 0, false);
    }
}

/// How long after the start of a refresh what is drawn in it and shown is
/// ready even in a slow one: four refreshes at 120 Hz, where most need three.
const AHEAD_NS: i64 = 33 * MS;
/// This far off a picture is late, and with the next one too the film goes
/// on at another beat: after a pause or a jump.
const OFF_BEAT_NS: i64 = 12 * MS;

/// When each picture of a film is to be seen. The program hands them over a
/// few ms early or late, and drawing one takes 7 ms, the next one 12: shown
/// as they come, one stays for 4 refreshes and the next one for 6. Android
/// shows a picture when it is told to, so each stays as long as in the film.
#[derive(Default)]
pub struct Beat {
    /// When the last one is due by the film's own clock.
    due_ns: i64,
    /// The refresh it is shown at.
    at_ns: i64,
    late: bool,
}

impl Beat {
    /// The time to give Android for a picture of a film with a new one every
    /// `film_ns`, drawn in the refresh that began at `vsync_ns`; one is seen
    /// at `shown_ns`. `None`: as soon as it can, the display is too slow to
    /// choose.
    pub fn picture(&mut self, vsync_ns: i64, shown_ns: i64, period_ns: i64, film_ns: i64) -> Option<i64> {
        if period_ns <= 0 || period_ns * 3 > film_ns + film_ns / 50 {
            *self = Self::default();
            return None;
        }
        let ready = vsync_ns + AHEAD_NS;
        let steps = (ready - self.due_ns + film_ns / 2) / film_ns;
        if steps <= 0 {
            return self.other(period_ns);
        }
        let refresh = |ns: i64| shown_ns + (ns - shown_ns + period_ns / 2).div_euclid(period_ns) * period_ns;
        let due = self.due_ns + steps * film_ns;
        let off = ready - due;
        let late = std::mem::replace(&mut self.late, off.abs() > OFF_BEAT_NS);
        if self.at_ns == 0 || late && self.late {
            (self.due_ns, self.at_ns, self.late) = (ready, refresh(ready), false);
        } else {
            // Slowly, or the unevenness would come through.
            self.due_ns = due + if self.late { 0 } else { off / 16 };
            // A due time between two refreshes must not go back and forth.
            let even = refresh(self.at_ns + steps * film_ns);
            let near = (even - self.due_ns).abs() * 4 <= period_ns * 3;
            self.at_ns = if near { even } else { refresh(self.due_ns) };
        }
        self.other(period_ns)
    }

    /// For a change beside the film, a subtitle or a progress bar: with the
    /// film's last picture, which it contains.
    pub fn other(&self, period_ns: i64) -> Option<i64> {
        // Android takes the first refresh after the time.
        (self.at_ns > 0).then(|| self.at_ns - period_ns / 2)
    }
}

#[cfg(test)]
mod tests {
    /// Films at 24, 23.976, 25 and 30 fps on a 120 Hz display, handed over
    /// 0 to 8 ms late, sometimes a refresh more: which refreshes they get.
    #[test]
    fn a_film_keeps_its_beat() {
        let period = 8_333_333;
        for (film_ns, exact_ns, gaps) in [
            (1_000_000_000_000 / 23_988, 41_666_667, 5..=5),
            (1_000_000_000_000 / 23_988, 41_708_333, 5..=6),
            (40 * MS, 40 * MS, 4..=5),
            (1_000_000_000_000 / 29_985, 33_333_333, 4..=4),
        ] {
            let mut beat = Beat::default();
            let (mut random, mut last, mut odd) = (7u32, 0, 0);
            for n in 0..2000i64 {
                random = random.wrapping_mul(1_103_515_245).wrapping_add(12345);
                let late = i64::from((random >> 16) % 8_000) * 1000 + if n % 40 == 39 { period } else { 0 };
                let drawn = (5 * MS + n * exact_ns + late + period - 1) / period * period;
                let at = beat.picture(drawn, drawn + 2 * period + 3 * MS, period, film_ns).unwrap() + period / 2;
                assert_eq!(at.rem_euclid(period), 3 * MS);
                // It can be ready by then, and doesn't wait long.
                assert!((11 * MS..=6 * period).contains(&(at - drawn)), "{n}: {}", at - drawn);
                let gap = (at - last) / period;
                if n > 40 {
                    assert!(gaps.contains(&gap), "{n}: {gap} at {exact_ns}");
                    odd += i64::from(gap != *gaps.end());
                }
                last = at;
                assert_eq!(beat.other(period), Some(at - period / 2));
            }
            // 25 per second: one of five stays shorter.
            assert!(exact_ns != 40 * MS || (380..=402).contains(&odd), "{odd}");
        }
    }

    #[test]
    fn a_jump_in_the_film_starts_a_new_beat() {
        let (period, film) = (8_333_333, 41_666_667);
        let mut beat = Beat::default();
        for n in 0..20 {
            beat.picture(n * 5 * period, n * 5 * period, period, film);
        }
        // A pause, and on almost half a picture later.
        beat.picture(997 * period, 997 * period, period, film);
        let drawn = 1002 * period;
        assert_eq!(beat.picture(drawn, drawn, period, film), Some(drawn + 4 * period - period / 2));
        // Something large right after it: with that one.
        assert_eq!(beat.picture(drawn + period, drawn + period, period, film), Some(drawn + 4 * period - period / 2));
        assert_eq!(beat.picture(drawn + 5 * period, drawn + 5 * period, period, film), Some(drawn + 9 * period - period / 2));
        // Too slow to choose.
        assert_eq!(beat.picture(drawn, drawn, 2 * period, film), None);
        assert_eq!(beat.other(2 * period), None);
    }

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

    /// Callbacks sent and pictures drawn within a second, for a program
    /// that draws `every` so many callbacks and changes `changed` percent.
    fn second(t: &mut Tempo, from_ns: i64, period_ns: i64, every: u32, changed: i64) -> (u32, u32) {
        let (mut sent, mut drawn) = (0, 0);
        for i in 0..1000 * MS / period_ns {
            let now = from_ns + i * period_ns;
            if t.send(now, period_ns) {
                sent += 1;
                if every > 0 && sent % every == 0 {
                    t.drew(now + MS, changed, 100);
                    drawn += 1;
                }
            }
        }
        (sent, drawn)
    }

    #[test]
    fn a_small_animation_calms_down_and_input_ends_it() {
        let mut t = Tempo::default();
        t.input(1000 * MS);
        second(&mut t, 1000 * MS, P, 1, 1);
        assert!(t.calm());
        let (sent, _) = second(&mut t, 2000 * MS, P, 1, 1);
        assert!((59..=61).contains(&sent), "{sent}");
        assert!(t.calm());
        t.input(3000 * MS);
        assert!(t.send(3000 * MS + 1, P) && t.send(3000 * MS + P, P));
        // The next half second is at full rate again.
        assert!((0..50).all(|i| t.send(3000 * MS + (i + 2) * P, P)));
    }

    #[test]
    fn a_page_that_only_asks_calms_down() {
        let mut t = Tempo::default();
        second(&mut t, 1000 * MS, P, 0, 0);
        second(&mut t, 2000 * MS, P, 0, 0);
        assert!(t.calm());
        assert!(t.next_ns(P).is_some());
        // It begins to draw much.
        t.drew(3000 * MS, 50, 100);
        assert!(!t.calm() && t.next_ns(P).is_none());
    }

    #[test]
    fn large_changes_keep_the_full_rate() {
        let mut t = Tempo::default();
        for i in 1..6 {
            assert_eq!(second(&mut t, i * 1000 * MS, P, 1, 94).0, 120);
        }
        assert!(!t.calm());
    }

    #[test]
    fn a_small_video_keeps_the_full_rate() {
        for every in [2, 4, 5] {
            let mut t = Tempo::default();
            for i in 1..6 {
                second(&mut t, i * 1000 * MS, P, every, 5);
            }
            assert!(!t.calm(), "every {every}");
        }
        // One that starts while only asking was calm.
        let mut t = Tempo::default();
        second(&mut t, 1000 * MS, P, 0, 0);
        second(&mut t, 2000 * MS, P, 0, 0);
        assert!(t.calm());
        second(&mut t, 3000 * MS, P, 2, 5);
        assert!(!t.calm());
    }

    #[test]
    fn a_slow_display_is_left_alone() {
        for hz in [60, 90] {
            let mut t = Tempo::default();
            let period = 1000 * MS / hz;
            for i in 1..5 {
                let (sent, _) = second(&mut t, i * 1000 * MS, period, 1, 1);
                assert!(sent as i64 >= hz - 1, "{sent} at {hz}");
            }
            assert_eq!(t.next_ns(period), None);
        }
    }

    #[test]
    fn a_pause_starts_over() {
        let mut t = Tempo::default();
        second(&mut t, 1000 * MS, P, 1, 1);
        second(&mut t, 2000 * MS, P, 1, 1);
        assert!(t.calm());
        assert!(t.send(9000 * MS, P));
        assert!(!t.calm());
    }
}
