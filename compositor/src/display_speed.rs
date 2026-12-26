//! The slowest display rate that shows a window well enough, from what is
//! drawn in it (notes/rendering.md "Refresh rate"). The rates are the
//! display's own, none is assumed.

use std::collections::VecDeque;

const MS: i64 = 1_000_000;
const SECOND_NS: i64 = 1000 * MS;

/// How long after input before the display slows down, and how much of
/// what is drawn is looked at. One still second is enough, though.
const LOOK_BACK_NS: i64 = 3 * SECOND_NS;
/// Fast motion without a touch gets the full rate this long.
const FAST_NS: i64 = 10 * SECOND_NS;
/// More pictures per second than a display at 60 shows.
const FAST: i64 = 66;
/// So few pictures in a second are a caret or a clock, and up to so many
/// don't end it.
const STILL: i64 = 5;
const STILL_TOO: i64 = 7;
/// Up to so many need no even rate: a terminal's status line, a slow
/// animation. A few of them need even less.
const SLOW: i64 = 22;
const FEW: i64 = 11;
const FEW_TOO: i64 = 14;
/// At the rate for them, large pictures so many refreshes in a row are more
/// than that; for a still window the second one is.
const MOVES: u32 = 6;
const WAKES: u32 = 2;
/// Something else than the film moves, at a multiple of its rate.
const NOT_A_FILM: u32 = 6;
/// Without a picture for so long, a film was paused or is over.
const PAUSE_NS: i64 = 250 * MS;
/// How often a film at its own rate gets a faster one for a second. At its
/// own it can't be told whether there would be more to show.
const LOOK_NS: i64 = 30 * SECOND_NS;
/// Android switches within a tenth of this.
const SWITCHED_NS: i64 = 2 * SECOND_NS;
/// How long a rate isn't asked for that Android didn't give.
const REFUSED_NS: i64 = 300 * SECOND_NS;
/// Multiples of it show what isn't a film.
const USUAL: i64 = 60;
/// What small or slow animations get at least, and those of few pictures.
const CALM_MHZ: i32 = 29_500;
const FEW_MHZ: i32 = 19_500;
/// A video among more pictures than this can't be told from chance.
const CROWDED: i64 = 41;
/// One picture in so many parts of the window is a large one. The progress
/// bar over a video is small.
const LARGE: i64 = 20;

/// What the display rate is there for.
#[derive(Clone, Copy, Default, Debug, PartialEq)]
enum Need {
    /// Input, or fast motion.
    #[default]
    Full,
    Usual,
    /// A video with so many pictures per second.
    Film(i64),
    /// Looking whether it still is that video.
    Look(i64),
    /// Only small things move, or not many pictures come.
    Calm,
    /// Even fewer.
    Few,
    Still,
}

/// Decides the rate for one window. Input brings the full rate back at once.
#[derive(Default)]
pub struct Speed {
    /// The display's rates in mHz, slowest first.
    rates: Vec<i32>,
    /// Those that Android didn't give when asked, and when.
    refused: Vec<(i32, i64)>,
    need: Need,
    /// The rate asked for, 0 for the fastest, and since when.
    now: i32,
    asked_ns: i64,
    /// The rate the display really has.
    given: i32,
    input_ns: i64,
    judged_ns: i64,
    /// What was drawn lately, but at no other rate: when, and whether it
    /// was large.
    pictures: VecDeque<(i64, bool)>,
    since_ns: i64,
    /// The last large picture, and how many refreshes in a row had one.
    large_ns: i64,
    run: u32,
    /// Nothing came for a while in a film, and now something does.
    paused: bool,
}

/// Whether `of` pictures per second come evenly at `mhz`.
fn even(mhz: i32, of: i64) -> bool {
    let (mhz, of) = (i64::from(mhz), of * 1000);
    let n = (mhz + of / 2) / of;
    n >= 1 && (mhz - n * of).abs() * 100 <= mhz
}

/// Pictures in a thousand seconds.
fn per_thousand(times: &[i64]) -> Option<i64> {
    let span = times.last()? - times.first()?;
    (span > 0).then(|| (times.len() as i64 - 1) * 1000 * SECOND_NS / span)
}

/// How many percent of the beats of `per_thousand` pictures in a thousand
/// seconds have one of `times` near, at the best phase. Whatever else is
/// drawn in between doesn't matter: a page has more than its video.
fn beats(times: &[i64], per_thousand: i64) -> i64 {
    // A video's picture waits for the next refresh, at 60 Hz.
    const NEAR: i64 = 9 * MS;
    let (Some(first), Some(last)) = (times.first(), times.last()) else { return 0 };
    let period = 1000 * SECOND_NS / per_thousand;
    let hits = |phase: i64| {
        let (mut next, mut near, mut all) = (times.iter().copied().peekable(), 0, 0);
        let mut beat = first + phase;
        while beat <= *last {
            while next.next_if(|ns| *ns < beat - NEAR).is_some() {}
            near += i64::from(next.peek().is_some_and(|ns| *ns <= beat + NEAR));
            (all, beat) = (all + 1, beat + period);
        }
        near * 100 / all.max(1)
    };
    (0..period / (2 * MS)).map(|n| hits(n * 2 * MS)).max().unwrap_or(0)
}

/// The video that fits `times` best, and how many percent. Between the
/// rates of Europe and America, which differ by a thousandth.
fn video(times: &[i64]) -> (i64, i64) {
    let rates: &[(i64, i64)] = match per_thousand(times).unwrap_or(0) {
        45_500..=51_000 => &[(48, 47_976), (50, 50_000)],
        all if all > CROWDED * 1000 => &[],
        _ => &[(24, 23_988), (25, 25_000), (30, 29_985)],
    };
    let (percent, of) = rates.iter().map(|(of, exact)| (beats(times, *exact), *of)).max().unwrap_or_default();
    (of, percent)
}

impl Speed {
    /// The rates the display can take, in mHz.
    pub fn set_rates(&mut self, mut rates: Vec<i32>) {
        rates.retain(|mhz| *mhz > 0);
        rates.sort_unstable();
        self.rates = rates;
    }

    /// The display runs at `mhz` now.
    pub fn given(&mut self, mhz: i32) {
        self.given = mhz;
    }

    /// Touch, pointer or key. True: the wish was for a slower display.
    pub fn input(&mut self, now_ns: i64) -> bool {
        self.need = Need::Full;
        self.input_ns = now_ns;
        self.start_over(now_ns);
        std::mem::take(&mut self.now) != 0
    }

    /// A picture was drawn in which `changed` of the window's `whole`
    /// pixels are new.
    pub fn drew(&mut self, now_ns: i64, changed: i64, whole: i64) {
        let large = changed * LARGE >= whole;
        if large {
            let gap = now_ns - std::mem::replace(&mut self.large_ns, now_ns);
            // One and a half refreshes.
            let in_a_row = gap.saturating_mul(i64::from(self.now)) < 1500 * SECOND_NS;
            self.run = if in_a_row { self.run + 1 } else { 1 };
            self.paused = gap > PAUSE_NS;
        }
        while self.pictures.front().is_some_and(|(ns, _)| now_ns - ns > LOOK_BACK_NS) {
            self.pictures.pop_front();
        }
        self.pictures.push_back((now_ns, large));
    }

    /// The display rate to ask for in mHz (0: the fastest), if that changes
    /// now, and when to look again without anything happening.
    pub fn check(&mut self, now_ns: i64) -> (Option<i32>, Option<i64>) {
        if self.since_ns == 0 {
            self.input_ns = now_ns;
            self.start_over(now_ns);
        }
        let paused = std::mem::take(&mut self.paused);
        let slow_for = now_ns - self.asked_ns;
        let more = match self.need {
            Need::Film(of) if self.now != 0 => {
                if slow_for > SWITCHED_NS && self.given > 0 && !even(self.given, of) {
                    // Like 40 Hz for the 48 of a Galaxy S23: worse than none.
                    self.refused.push((self.now, now_ns));
                    Some(if of < 48 { Need::Usual } else { self.need })
                } else if i64::from(self.now) > of * 1500 {
                    // The film leaves refreshes empty: other motion shows.
                    (self.run >= NOT_A_FILM).then_some(Need::Usual)
                } else if paused && slow_for > PAUSE_NS {
                    Some(Need::Usual)
                } else {
                    (slow_for > LOOK_NS).then_some(Need::Look(of))
                }
            }
            Need::Calm | Need::Few if self.run >= MOVES => Some(Need::Usual),
            Need::Still if self.run >= WAKES => Some(Need::Few),
            _ => None,
        };
        self.need = match more {
            Some(need) => need,
            None if now_ns - self.judged_ns >= SECOND_NS => self.judge(now_ns),
            None => self.need,
        };
        self.refused.retain(|(_, since)| now_ns - since < REFUSED_NS);
        let wanted = self.rate_for(self.need);
        let change = (wanted != self.now).then_some(wanted);
        if change.is_some() {
            (self.now, self.asked_ns) = (wanted, now_ns);
            self.start_over(now_ns);
        }
        (change, (self.need != Need::Still).then_some(self.judged_ns + SECOND_NS))
    }

    /// A second is over: what the window needs from what came lately.
    fn judge(&mut self, now_ns: i64) -> Need {
        self.judged_ns = now_ns;
        if let Need::Look(of) = self.need {
            let times = self.times(now_ns, SECOND_NS, true);
            let (best, percent) = video(&times);
            let still = best == of && percent >= 85;
            return if still { Need::Film(of) } else { Need::Usual };
        }
        let unused = now_ns - self.input_ns;
        if unused < LOOK_BACK_NS {
            return self.need;
        }
        if self.times(now_ns, SECOND_NS, false).len() as i64 <= if self.need == Need::Still { STILL_TOO } else { STILL } {
            // Any rate shows a still window.
            return Need::Still;
        }
        if now_ns - self.since_ns < LOOK_BACK_NS {
            return self.need;
        }
        let times = self.times(now_ns, LOOK_BACK_NS, true);
        let per_second = |pictures: usize| pictures as i64 * SECOND_NS / LOOK_BACK_NS;
        let (all, large) = (per_second(self.times(now_ns, LOOK_BACK_NS, false).len()), per_second(times.len()));
        if all <= if self.need == Need::Few { FEW_TOO } else { FEW } {
            return Need::Few;
        }
        if matches!(self.need, Need::Film(_)) {
            // check() finds its end.
            return self.need;
        }
        match self.film(&times) {
            Some(film) => film,
            None if large <= STILL || all <= SLOW => Need::Calm,
            None if all >= FAST && unused < FAST_NS => self.need,
            None => Need::Usual,
        }
    }

    /// When the pictures of the last `span` came.
    fn times(&self, now_ns: i64, span: i64, only_large: bool) -> Vec<i64> {
        let lately = self.pictures.iter().skip_while(|(ns, _)| now_ns - ns >= span);
        lately.filter(|(_, large)| *large || !only_large).map(|(ns, _)| *ns).collect()
    }

    /// What these pictures of LOOK_BACK_NS need if they are a video.
    fn film(&self, times: &[i64]) -> Option<Need> {
        let usual = self.slowest(USUAL);
        if self.now != 0 && self.now < usual {
            // Every refresh has one here, whatever it is.
            return None;
        }
        let (of, percent) = video(times);
        if (times.len() as i64) < of * LOOK_BACK_NS / SECOND_NS * 9 / 10 {
            return None;
        }
        // Chance reaches 90 from 30 per second on, and 80 below.
        if percent < if of >= 30 { 95 } else { 90 } {
            return None;
        }
        // From 48 on they lose too much at 60 Hz. 25 per second are there
        // what every computer shows.
        let own = self.slowest(of);
        Some(if of >= 48 || (own != 0 && (own < usual || usual == 0)) { Need::Film(of) } else { Need::Usual })
    }

    /// In mHz, 0 for the fastest.
    fn rate_for(&self, need: Need) -> i32 {
        let at_least = |least: i32| self.rates.iter().copied().find(|mhz| *mhz >= least).unwrap_or(0);
        let rate = match need {
            Need::Full => 0,
            Need::Usual => self.slowest(USUAL),
            Need::Film(of) => self.slowest(of),
            Need::Look(of) => Some(self.slowest(USUAL)).filter(|mhz| even(*mhz, of) && *mhz > self.slowest(of)).unwrap_or(0),
            Need::Calm => at_least(CALM_MHZ),
            Need::Few => at_least(FEW_MHZ),
            Need::Still => at_least(1),
        };
        self.rates.last().filter(|fastest| rate < **fastest).map_or(0, |_| rate)
    }

    /// The slowest rate at which `of` pictures per second come evenly. 0 if
    /// there is none or it is the fastest.
    fn slowest(&self, of: i64) -> i32 {
        let refused = |mhz: &i32| self.refused.iter().any(|(refused, _)| refused == mhz);
        let found = self.rates.iter().copied().find(|mhz| !refused(mhz) && even(*mhz, of)).unwrap_or(0);
        self.rates.last().filter(|fastest| found < **fastest).map_or(0, |_| found)
    }

    fn start_over(&mut self, now_ns: i64) {
        (self.since_ns, self.judged_ns, self.run) = (now_ns, now_ns, 0);
        self.pictures.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const ALL: i64 = 1000;

    /// The rates of a Galaxy S23, in no order.
    fn s23() -> (Speed, i64) {
        with(vec![120_000, 96_000, 60_000, 48_000, 30_000, 24_000, 10_000])
    }

    fn with(rates: Vec<i32>) -> (Speed, i64) {
        let mut s = Speed::default();
        s.set_rates(rates);
        let mut now = 5000 * MS;
        assert_eq!(s.check(now).0, None);
        now += MS;
        (s, now)
    }

    /// What is drawn: pictures per thousand seconds, and how much is new in
    /// them.
    #[derive(Clone, Copy)]
    struct Draws(i64, i64);

    /// `seconds` of all of that on a display that takes the rates asked
    /// for; returns those.
    fn play(s: &mut Speed, now: &mut i64, seconds: i64, all: &[Draws]) -> Vec<i32> {
        let mut changes = Vec::new();
        let (from, fastest) = (*now, s.rates.last().copied().unwrap_or(120_000));
        let mut shown: Vec<i64> = vec![0; all.len()];
        while *now < from + seconds * SECOND_NS {
            *now += 1000 * SECOND_NS / i64::from(if s.now == 0 { fastest } else { s.now });
            let mut changed = 0;
            for (i, Draws(rate, new)) in all.iter().enumerate() {
                let due = (*now - from) / 1000 * rate / SECOND_NS;
                if due > shown[i] {
                    (shown[i], changed) = (due, changed + new);
                }
            }
            if changed > 0 {
                s.drew(*now, changed, ALL);
            }
            let (change, at) = s.check(*now);
            // Nothing else calls it.
            assert!(changed > 0 || at.is_some() || s.need == Need::Still);
            changes.extend(change);
        }
        changes
    }

    fn large(rate: i64) -> [Draws; 1] {
        [Draws(rate * 1000, 300)]
    }

    #[test]
    fn a_still_window_gets_the_slowest_rate_there_is() {
        for (rates, slow) in [(vec![120_000, 60_000, 10_000], 10_000), (vec![60_000, 120_000, 90_000], 60_000)] {
            for rate in [0, 1, 3, 5] {
                let (mut s, mut now) = with(rates.clone());
                assert_eq!(play(&mut s, &mut now, 2, &large(rate)), [], "{rate}");
                assert_eq!(play(&mut s, &mut now, 60, &large(rate)), [slow], "{rate}");
                assert!(s.input(now));
                assert!(!s.input(now + MS));
            }
        }
        for rates in [vec![], vec![60_000]] {
            let (mut s, mut now) = with(rates);
            assert_eq!(play(&mut s, &mut now, 20, &[]), []);
        }
    }

    #[test]
    fn little_that_moves_gets_30_or_less() {
        // Spinners, terminals at work.
        for (draws, hz) in [
            (Draws(60_000, 5), 30_000),
            (Draws(120_000, 5), 30_000),
            (Draws(16_000, 600), 30_000),
            (Draws(20_000, 600), 30_000),
            (Draws(9_500, 1000), 24_000),
            (Draws(8_300, 5), 24_000),
        ] {
            let (mut s, mut now) = s23();
            assert_eq!(play(&mut s, &mut now, 2, &[draws]), []);
            assert_eq!(play(&mut s, &mut now, 60, &[draws]), [hz]);
            // It ends, and starts again.
            assert_eq!(play(&mut s, &mut now, 5, &[]), [10_000]);
            let changes = play(&mut s, &mut now, 15, &[draws]);
            assert_eq!((changes[0], changes.last()), (24_000, Some(&hz)), "{changes:?}");
        }
    }

    #[test]
    fn what_starts_to_move_wakes_the_display() {
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 9, &large(1)), [10_000]);
        let from = now;
        assert_eq!(play(&mut s, &mut now, 1, &large(60)), [24_000, 60_000]);
        assert!(s.asked_ns - from < 600 * MS);
        // Much motion in what was a small animation.
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 9, &[Draws(60_000, 5)]), [30_000]);
        assert_eq!(play(&mut s, &mut now, 1, &large(60)), [60_000]);
    }

    #[test]
    fn motion_gets_60_and_a_fast_one_the_full_rate_for_a_while() {
        for rate in [28, 35, 45, 60] {
            let (mut s, mut now) = s23();
            assert_eq!(play(&mut s, &mut now, 2, &large(rate)), [], "{rate}");
            assert_eq!(play(&mut s, &mut now, 60, &large(rate)), [60_000], "{rate}");
        }
        for rate in [90, 120] {
            let (mut s, mut now) = s23();
            assert_eq!(play(&mut s, &mut now, 9, &large(rate)), [], "{rate}");
            assert_eq!(play(&mut s, &mut now, 60, &large(rate)), [60_000], "{rate}");
        }
    }

    #[test]
    fn videos_get_their_own_rate() {
        for (rate, hz) in [(24_000, 24_000), (23_976, 24_000), (25_000, 60_000), (30_000, 30_000), (29_970, 30_000), (48_000, 48_000)] {
            let (mut s, mut now) = s23();
            s.given = 0;
            assert_eq!(play(&mut s, &mut now, 2, &[Draws(rate, 300)]), [], "{rate}");
            assert_eq!(play(&mut s, &mut now, 30, &[Draws(rate, 300)]), [hz], "{rate}");
        }
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 30, &large(50)), []);
    }

    #[test]
    fn a_progress_bar_does_not_hide_the_video() {
        for (rate, hz) in [(24, 24_000), (30, 30_000)] {
            let (mut s, mut now) = s23();
            let draws = [Draws(rate * 1000, 120), Draws(10_300, 4)];
            assert_eq!(play(&mut s, &mut now, 30, &draws), [hz], "{rate}");
        }
    }

    #[test]
    fn a_page_does_not_hide_its_video() {
        // YouTube draws a glow around it, 15 times per second.
        for (rate, hz) in [(23_976, 24_000), (24_000, 24_000), (25_000, 60_000), (29_970, 30_000), (30_000, 30_000)] {
            let (mut s, mut now) = s23();
            let draws = [Draws(rate, 120), Draws(14_700, 230)];
            let changes = play(&mut s, &mut now, 40, &draws);
            assert_eq!(changes.last(), Some(&hz), "{rate}: {changes:?}");
        }
    }

    #[test]
    fn missing_pictures_do_not_hide_the_video() {
        // At 60 Hz, every 25th is missing.
        let shown = |rate: i64| -> Vec<i64> {
            let waits = |n: i64| (n * 1000 * 60 + rate - 1) / rate * SECOND_NS / 60;
            (0..rate * 3 / 1000).filter(|n| n % 25 != 9).map(waits).collect()
        };
        for (rate, of) in [(23_976, 24), (25_000, 25), (29_970, 30), (50_000, 50)] {
            let (found, percent) = video(&shown(rate));
            assert!(found == of && percent >= 95, "{rate}: {found} {percent}");
        }
        assert_eq!(video(&[]).1, 0);
        assert_eq!(per_thousand(&[5]), None);
    }

    #[test]
    fn chance_is_no_video() {
        // The refreshes with a picture, at 60 Hz.
        let mut random = 12345u32;
        for per_second in [24, 30, 34, 38, 48, 50] {
            for _ in 0..50 {
                let mut times = Vec::new();
                for n in 0..180 {
                    random = random.wrapping_mul(1_103_515_245).wrapping_add(12345);
                    if (random >> 16) % 60 < per_second {
                        times.push(n * SECOND_NS / 60);
                    }
                }
                let (of, percent) = video(&times);
                assert!(percent < if of >= 30 { 95 } else { 90 }, "{per_second}: {of} {percent}");
            }
        }
    }

    #[test]
    fn the_display_decides_which_rates_there_are() {
        for (rates, film, pal, video, fifty) in [
            (vec![], 0, 0, 0, 0),
            (vec![60_000], 0, 0, 0, 0),
            (vec![120_000, 60_000], 60_000, 60_000, 60_000, 0),
            (vec![90_000, 59_940], 59_940, 59_940, 59_940, 0),
            (vec![144_000, 120_000, 90_000, 72_000, 60_000, 50_000], 60_000, 50_000, 60_000, 50_000),
            (vec![120_000, 60_000, 30_000, 25_000], 60_000, 25_000, 30_000, 0),
        ] {
            for (rate, wanted) in [(24, film), (25, pal), (30, video), (50, fifty)] {
                let (mut s, mut now) = with(rates.clone());
                let changes = play(&mut s, &mut now, 9, &large(rate));
                assert_eq!(changes, if wanted == 0 { vec![] } else { vec![wanted] }, "{rate} on {rates:?}");
            }
        }
    }

    #[test]
    fn a_video_at_its_own_rate_is_looked_at_now_and_then() {
        for (rate, look) in [(24, 0), (30, 60_000)] {
            let (mut s, mut now) = s23();
            let own = rate as i32 * 1000;
            assert_eq!(play(&mut s, &mut now, 5, &large(rate)), [own]);
            assert_eq!(play(&mut s, &mut now, 31, &large(rate)), [look, own]);
            // Another one since then, that can't show more than that.
            assert_eq!(play(&mut s, &mut now, 20, &large(60)), []);
            assert_eq!(play(&mut s, &mut now, 15, &large(60))[0], look);
            assert_eq!(play(&mut s, &mut now, 9, &large(60)), []);
            assert_eq!(s.now, 60_000);
        }
    }

    #[test]
    fn a_video_after_a_pause_is_looked_at_again() {
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 5, &large(24)), [24_000]);
        assert_eq!(play(&mut s, &mut now, 1, &[]), []);
        assert_eq!(play(&mut s, &mut now, 9, &large(24)), [60_000, 24_000]);
        assert_eq!(play(&mut s, &mut now, 5, &[]), [10_000]);
        assert_eq!(s.check(now + MS), (None, None));
        now += 3600 * SECOND_NS;
        assert_eq!(play(&mut s, &mut now, 9, &large(30)), [24_000, 60_000, 30_000]);
    }

    #[test]
    fn a_rate_that_android_does_not_give_is_not_asked_for_for_a_while() {
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 5, &large(48)), [48_000]);
        s.given(40_000);
        assert_eq!(play(&mut s, &mut now, 1, &large(48)), [96_000]);
        // Even too: nothing is wrong with that.
        s.given(96_000);
        assert_eq!(play(&mut s, &mut now, 20, &large(48)), []);
        s.given(120_000);
        assert_eq!(play(&mut s, &mut now, 20, &large(48)), [0]);
        // With Android's keyboard open there is no 24 on a Galaxy.
        let (mut s, mut now) = s23();
        s.given(60_000);
        assert_eq!(play(&mut s, &mut now, 100, &large(24))[..2], [24_000, 60_000]);
        s.given(24_000);
        play(&mut s, &mut now, 400, &large(24));
        assert_eq!(s.now, 24_000);
    }

    #[test]
    fn something_else_in_a_film_brings_60_at_once() {
        let (mut s, mut now) = with(vec![120_000, 60_000, 48_000]);
        assert_eq!(play(&mut s, &mut now, 5, &large(24)), [48_000]);
        assert_eq!(play(&mut s, &mut now, 5, &large(24)), []);
        assert_eq!(play(&mut s, &mut now, 1, &large(60)), [60_000]);
    }

    #[test]
    fn a_scroll_bar_that_fades_is_no_film() {
        let (mut s, mut now) = s23();
        s.input(now);
        assert_eq!(play(&mut s, &mut now, 2, &large(120)), []);
        assert_eq!(play(&mut s, &mut now, 1, &large(50)), []);
        assert_eq!(play(&mut s, &mut now, 2, &[]), [10_000]);
    }

    #[test]
    fn input_starts_the_wait_again() {
        let (mut s, mut now) = s23();
        for _ in 0..10 {
            s.input(now);
            assert_eq!(play(&mut s, &mut now, 2, &large(60)), []);
        }
    }

    /// The Activity leaves out what is below the minimum chosen for a window.
    #[test]
    fn not_slower_than_the_slowest_of_the_rates() {
        let from_60 = vec![120_000, 96_000, 60_000];
        for draws in [vec![], vec![Draws(9_000, 300)], large(24).to_vec(), large(30).to_vec()] {
            let (mut s, mut now) = with(from_60.clone());
            assert_eq!(play(&mut s, &mut now, 10, &draws), [60_000]);
        }
        let (mut s, mut now) = with(vec![120_000]);
        assert_eq!(play(&mut s, &mut now, 10, &[]), []);
        // Chosen while the window is still, and back.
        let (mut s, mut now) = s23();
        assert_eq!(play(&mut s, &mut now, 5, &[]), [10_000]);
        let all = s.rates.clone();
        s.set_rates(from_60);
        assert_eq!(s.check(now).0, Some(60_000));
        s.set_rates(all);
        assert_eq!(s.check(now).0, Some(10_000));
    }
}
