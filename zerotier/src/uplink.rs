//! What the node does about the phone moving between networks. Pure
//! logic; the driver does the sending. `awake` is a clock (ms) that stands
//! still while the phone sleeps. See notes/zerotier.md ("Changing
//! networks") for why.

use std::io;

/// How long IPv4 gets to answer on a new network before IPv6 is tried.
const V4_WAIT_MS: i64 = 10_000;

/// Whether the core may use IPv6 on the phone's current network: only
/// where IPv4 doesn't work. ZeroTier's roots relay to a device's IPv6
/// address when they know one, for more than 8 minutes after it's gone,
/// so one learned on mobile data would cut the phone off on a Wi-Fi
/// without IPv6.
pub struct Families {
    since: i64,
    v4_heard: bool,
    v6: bool,
}

impl Families {
    /// A new network.
    pub fn new(awake: i64) -> Self {
        Families { since: awake, v4_heard: false, v6: false }
    }

    /// Something arrived over IPv4.
    pub fn heard_v4(&mut self) {
        self.v4_heard = true;
    }

    /// Sending over IPv4 failed.
    pub fn v4_failed(&mut self, e: &io::Error) {
        if matches!(e.raw_os_error(), Some(libc::ENETUNREACH | libc::EHOSTUNREACH | libc::EADDRNOTAVAIL)) {
            self.v6 |= !self.v4_heard;
        }
    }

    pub fn tick(&mut self, awake: i64) {
        self.v6 |= !self.v4_heard && awake - self.since >= V4_WAIT_MS;
    }

    /// Stays true until the next network: the core has IPv6 paths then.
    pub fn v6(&self) -> bool {
        self.v6
    }
}

/// When to start the core over because no exit node answers: the network
/// may have changed without Android saying so, or a root lost its way
/// back to the phone. Seldom after a while: the exit node may be off.
#[derive(Default)]
pub struct Rescue {
    /// The silence when the count began.
    base: i64,
    tries: u32,
}

impl Rescue {
    /// The silence (ms) at which the core starts over the nth time.
    fn at(n: u32) -> i64 {
        1000 * match n {
            0 => 8,
            1 => 30,
            2 => 90,
            n => 300 * (i64::from(n) - 2),
        }
    }

    /// The core starts over now for another reason.
    pub fn restarted(&mut self, silence: i64) {
        *self = Rescue { base: silence, tries: 0 };
    }

    /// `silence`: how long every exit node has owed an answer.
    pub fn due(&mut self, silence: i64) -> bool {
        if silence < self.base || silence == 0 {
            *self = Rescue::default();
        }
        let due = silence > 0 && silence - self.base >= Self::at(self.tries);
        if due {
            self.tries += 1;
        }
        due
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn err(code: i32) -> io::Error {
        io::Error::from_raw_os_error(code)
    }

    #[test]
    fn no_ipv6_where_ipv4_answers() {
        let mut f = Families::new(1_000);
        f.tick(1_500);
        assert!(!f.v6());
        f.heard_v4();
        f.tick(3_600_000);
        // Out of reach for a while, same network.
        f.v4_failed(&err(libc::ENETUNREACH));
        assert!(!f.v6());
    }

    #[test]
    fn ipv6_at_once_without_an_ipv4_route() {
        let mut f = Families::new(0);
        f.v4_failed(&err(libc::EAGAIN));
        assert!(!f.v6());
        f.v4_failed(&err(libc::ENETUNREACH));
        assert!(f.v6());
        f.heard_v4();
        assert!(f.v6());
    }

    #[test]
    fn ipv6_when_ipv4_stays_silent() {
        let mut f = Families::new(5_000);
        f.tick(14_999);
        assert!(!f.v6());
        f.tick(15_000);
        assert!(f.v6());
    }

    fn rescues(r: &mut Rescue, silence: impl Iterator<Item = i64>) -> Vec<i64> {
        silence.map(|s| s * 500).filter(|&s| r.due(s)).collect()
    }

    #[test]
    fn rescues_get_rarer() {
        let mut r = Rescue::default();
        assert_eq!(rescues(&mut r, 0..2_500), [8_000, 30_000, 90_000, 300_000, 600_000, 900_000, 1_200_000]);
        // Answered in between: from the start.
        assert!(!r.due(0));
        assert_eq!(rescues(&mut r, 0..100), [8_000, 30_000]);
    }

    #[test]
    fn a_rescue_waits_after_a_network_change() {
        let mut r = Rescue::default();
        r.restarted(100_000);
        assert_eq!(rescues(&mut r, 200..280), [108_000, 130_000]);
        assert!(!r.due(0));
        assert!(r.due(8_000));
    }
}
