//! When a route-all network's exit node is asked for a sign of life, and
//! whether it counts as reachable. Pure logic; the driver sends the
//! requests ([`Bridge::probe_exit`](crate::bridge::Bridge::probe_exit)).

/// How often an answering exit node is asked.
const PROBE_MS: i64 = 10_000;
/// How often while it owes an answer, for the first [`QUICK`] requests:
/// programs wait for the first answer, and requests get lost while the
/// members are still exchanging certificates.
const RETRY_MS: i64 = 1_000;
const QUICK: u32 = 30;
/// Unreachable: this many requests in a row, over this long, unanswered.
const LOST: u32 = 3;
const LOST_MS: i64 = 30_000;

/// One exit node. Times are of two clocks: `now` runs on while the phone
/// sleeps, `awake` doesn't. Silence during sleep means nothing.
pub struct Exit {
    /// When it last sent anything, as last noted.
    heard: Option<i64>,
    /// Heard from since [`new`](Self::new).
    answered: bool,
    /// Requests since it was last heard, the last one's `now` and the
    /// first one's `awake`.
    asked: u32,
    asked_at: i64,
    since: i64,
}

impl Exit {
    /// `heard`: when it last sent anything, before this connection.
    pub fn new(heard: Option<i64>) -> Self {
        Exit { heard, answered: false, asked: 0, asked_at: 0, since: 0 }
    }

    /// `heard`: when it last sent anything.
    pub fn note(&mut self, heard: Option<i64>) {
        if heard.is_some() && heard != self.heard {
            self.asked = 0;
            self.answered = true;
        }
        self.heard = heard;
    }

    /// True when a request is due.
    pub fn due(&self, now: i64) -> bool {
        let wait = if (1..QUICK).contains(&self.asked) { RETRY_MS } else { PROBE_MS };
        // The wall clock may be set back.
        !(0..wait).contains(&(now - self.asked_at))
    }

    /// A request goes out.
    pub fn ask(&mut self, now: i64, awake: i64) {
        if self.asked == 0 {
            self.since = awake;
        }
        self.asked = self.asked.saturating_add(1);
        self.asked_at = now;
    }

    /// How long it has owed an answer; 0 when it doesn't.
    pub fn silence(&self, awake: i64) -> i64 {
        if self.asked < LOST { 0 } else { awake - self.since }
    }

    pub fn ok(&self, awake: i64) -> bool {
        self.answered && (self.asked < LOST || awake - self.since < LOST_MS)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Runs one tick; true when a request goes out.
    fn tick(e: &mut Exit, heard: Option<i64>, now: i64, awake: i64) -> bool {
        e.note(heard);
        let due = e.due(now);
        if due {
            e.ask(now, awake);
        }
        due
    }

    #[test]
    fn asked_every_second_until_the_first_answer() {
        let mut e = Exit::new(None);
        let t = 1_000_000;
        let asked: Vec<i64> = (0..10).map(|i| i * 500).filter(|d| tick(&mut e, None, t + d, *d)).collect();
        assert_eq!(asked, [0, 1000, 2000, 3000, 4000]);
        assert!(!e.ok(4_500));
        // Answered: ok, and back to every 10 s.
        assert!(!tick(&mut e, Some(t + 4_200), t + 5_000, 5_000));
        assert!(e.ok(5_000));
        assert!(!tick(&mut e, Some(t + 4_200), t + 13_500, 13_500));
        assert!(tick(&mut e, Some(t + 4_200), t + 14_000, 14_000));
    }

    #[test]
    fn a_silent_exit_is_asked_less_after_a_while() {
        let mut e = Exit::new(None);
        let asked = (0..240).filter(|i| tick(&mut e, None, 1_000_000 + i * 500, i * 500)).count();
        // 30 in the first 30 s, then one every 10 s.
        assert_eq!(asked, 30 + 9);
    }

    #[test]
    fn unreachable_after_half_a_minute_of_silence() {
        let mut e = Exit::new(None);
        let t = 1_000_000;
        tick(&mut e, Some(t), t, 0);
        let gone = (0..200).map(|i| i * 500).find(|&d| {
            tick(&mut e, Some(t), t + d, d);
            !e.ok(d)
        });
        assert_eq!(gone, Some(30_000));
        assert_eq!(e.silence(30_000), 30_000);
        // One answer and it's back.
        e.note(Some(t + 40_000));
        assert!(e.ok(40_000));
        assert_eq!(e.silence(40_000), 0);
    }

    #[test]
    fn sleep_is_not_silence() {
        let mut e = Exit::new(None);
        let t = 1_000_000;
        tick(&mut e, Some(t), t, 0);
        tick(&mut e, Some(t + 100), t + 500, 500);
        // Asleep for an hour, 20 ms after a request whose answer got lost.
        assert!(tick(&mut e, Some(t + 100), t + 10_000, 10_000));
        assert!(tick(&mut e, Some(t + 100), t + 3_600_000, 10_020));
        assert!(e.ok(10_020));
        e.note(Some(t + 3_600_100));
        assert!(e.ok(10_120));
        // Waking for a moment every 10 minutes, no answer caught: not 30 s awake.
        for i in 1..20 {
            tick(&mut e, Some(t + 3_600_100), t + 3_600_100 + i * 600_000, 10_120 + i * 50);
            assert!(e.ok(10_120 + i * 50));
        }
    }

    #[test]
    fn an_answer_from_before_does_not_count() {
        let mut e = Exit::new(Some(500));
        assert!(tick(&mut e, Some(500), 1_000_000, 0));
        assert!(!e.ok(0));
        e.note(Some(1_000_100));
        assert!(e.ok(100));
    }

    #[test]
    fn a_clock_set_back_does_not_stop_the_requests() {
        let mut e = Exit::new(None);
        assert!(tick(&mut e, None, 1_000_000, 0));
        assert!(tick(&mut e, None, 1_000, 500));
    }
}
