//! Which pointer emulation a window gets (pointer_emulation.rs). Pure, so it
//! can be unit tested on the host.

use std::collections::HashMap;

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Mode {
    None,
    #[default]
    Hover,
    Full,
}

impl Mode {
    /// The JNI encoding, shared with Kotlin's `PointerEmulation.ordinal`.
    pub fn from_index(i: i32) -> Option<Mode> {
        match i {
            0 => Some(Mode::None),
            1 => Some(Mode::Hover),
            2 => Some(Mode::Full),
            _ => None,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Mode::None => "none",
            Mode::Hover => "hover",
            Mode::Full => "full",
        }
    }
}

#[derive(Default)]
pub struct Modes {
    pub global: Mode,
    /// Launch overrides by the launched program's session id.
    pub sessions: HashMap<i32, Mode>,
    /// What the own entry of a host's (`ActivityId`) window says; `None`:
    /// the global setting.
    pub hosts: HashMap<String, Option<Mode>>,
}

impl Modes {
    /// Whether any window may want the pointer.
    pub fn want_pointer(&self) -> bool {
        self.global != Mode::None
            || self.sessions.values().any(|m| *m != Mode::None)
            || self.hosts.values().flatten().any(|m| *m != Mode::None)
    }

    /// Mode of the window on `host`; `session` is its process's.
    pub fn of(&self, host: &str, session: impl FnOnce() -> Option<i32>) -> Mode {
        if let Some(own) = self.hosts.get(host) {
            return own.unwrap_or(self.global);
        }
        if self.sessions.is_empty() {
            return self.global;
        }
        session().and_then(|sid| self.sessions.get(&sid)).copied().unwrap_or(self.global)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_window_goes_by_its_own_entry_before_its_process() {
        let mut m = Modes::default();
        m.sessions.insert(7, Mode::Full);
        // Two websites in a browser that was launched with an override.
        m.hosts.insert("site".into(), Some(Mode::None));
        m.hosts.insert("plain".into(), None);
        assert_eq!(m.of("site", || Some(7)), Mode::None);
        assert_eq!(m.of("plain", || Some(7)), Mode::Hover);
        // A window nothing is known about.
        assert_eq!(m.of("other", || Some(7)), Mode::Full);
        assert_eq!(m.of("other", || Some(8)), Mode::Hover);
        assert_eq!(m.of("other", || None), Mode::Hover);
        m.global = Mode::Full;
        assert_eq!(m.of("plain", || None), Mode::Full);
    }

    #[test]
    fn a_pointer_is_wanted_while_any_window_may_use_it() {
        let mut m = Modes { global: Mode::None, ..Default::default() };
        m.hosts.insert("a".into(), None);
        m.hosts.insert("b".into(), Some(Mode::None));
        assert!(!m.want_pointer());
        m.hosts.insert("b".into(), Some(Mode::Full));
        assert!(m.want_pointer());
    }
}
