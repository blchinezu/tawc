//! Whether a program that enables text input really wants text.
//!
//! SDL 2 turns text input on by itself for every program, so a tap in a
//! game would raise the keyboard. It says nothing about a field, neither
//! then nor when the program asks for text ([`says_nothing`]). But its own
//! enable is part of how it handles getting keyboard focus. So a ping goes
//! out right behind the focus events ([`FocusReply`]), and since programs
//! handle events in order, an enable that comes before the pong is SDL's
//! own and one after it is the program's.
//!
//! An X11 window has nobody to ping, and needs none: its text inputs are
//! TAWC's own GTK module (x11_text_input.rs), which only speaks up for a
//! field, but describes a plain one just as little (Chromium).

/// `zwp_text_input_v3` content hint: the field has several lines.
const MULTILINE: u32 = 0x200;

/// Whether a content type is what SDL 2 sends every time, which describes
/// nothing: normal text, with several lines from sdl2-compat. A program on
/// SDL 3 that asks for text adds at least spell checking.
pub fn says_nothing(hint: u32, purpose: u32) -> bool {
    hint & !MULTILINE == 0 && purpose == 0
}

/// Whether the program that got focus was asked for a sign.
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Ping {
    Sent,
    /// Not yet: it still owes a pong.
    Owed,
    /// It has no Wayland window to ask.
    Nobody,
}

/// Whether the focused program has handled that it got focus.
#[derive(Default)]
pub struct FocusReply {
    done: bool,
    /// The pong to come is for a ping from before the last focus change.
    stale: bool,
}

impl FocusReply {
    /// Focus moved, and the program behind it got a ping or not.
    pub fn focus_moved(&mut self, ping: Ping) {
        *self = Self { done: ping == Ping::Nobody, stale: ping == Ping::Owed };
    }

    /// The focused program's pong came. True when it needs another ping.
    pub fn pong(&mut self) -> bool {
        self.done = !self.stale;
        std::mem::take(&mut self.stale)
    }

    pub fn done(&self) -> bool {
        self.done
    }
}

/// Whether the program behind a text input that describes nothing asked
/// for text.
#[derive(Default)]
pub struct TextWish {
    asked: bool,
}

impl TextWish {
    /// It was enabled; `focus_done` from [`FocusReply::done`], false without
    /// focus. True when the program wants text: it asks now, or it did
    /// before focus went away and SDL enables again for it.
    pub fn enable(&mut self, focus_done: bool) -> bool {
        self.asked |= focus_done;
        self.asked
    }

    /// It was disabled while it had focus, so not because focus left.
    pub fn disable(&mut self) {
        self.asked = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_content_types() {
        assert!(says_nothing(0, 0) && says_nothing(MULTILINE, 0));
        // SDL 3's default (completion, spell check, capitals), a password.
        assert!(!says_nothing(MULTILINE | 0x7, 0) && !says_nothing(0, 8));
    }

    #[test]
    fn only_enables_after_the_pong_count() {
        let (mut focus, mut wish) = (FocusReply::default(), TextWish::default());
        // SDL 2 at its start, then with focus.
        assert!(!wish.enable(focus.done()));
        focus.focus_moved(Ping::Sent);
        assert!(!wish.enable(focus.done()));
        assert!(!focus.pong());
        assert!(wish.enable(focus.done()));
        // Back from another window: still wanted.
        focus.focus_moved(Ping::Sent);
        assert!(wish.enable(focus.done()));
        wish.disable();
        assert!(!wish.enable(focus.done()));
    }

    #[test]
    fn a_pong_for_an_older_focus_does_not_count() {
        let mut focus = FocusReply::default();
        focus.focus_moved(Ping::Sent);
        // A busy program: focus left and came back before it answered.
        focus.focus_moved(Ping::Owed);
        assert!(focus.pong() && !focus.done());
        assert!(!focus.pong() && focus.done());
    }

    #[test]
    fn an_x11_program_is_taken_at_its_word() {
        let (mut focus, mut wish) = (FocusReply::default(), TextWish::default());
        focus.focus_moved(Ping::Nobody);
        assert!(wish.enable(focus.done()));
        wish.disable();
        assert!(wish.enable(focus.done()));
        // From there to an SDL game.
        focus.focus_moved(Ping::Sent);
        assert!(!TextWish::default().enable(focus.done()));
    }
}
