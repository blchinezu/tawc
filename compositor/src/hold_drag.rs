//! When a finger drags something: it rests, then moves. Only the decisions;
//! `event_loop.rs` acts on them. Plain std so it is host-testable:
//! `rustc --edition 2021 --test compositor/src/hold_drag.rs`.
//! See notes/drag-and-drop.md.

/// A finger resting this long and then moving drags. Long presses are this
/// long in GTK and Firefox.
const HOLD_MS: u32 = 500;
/// Movement (logical px) that makes a swipe, before [`HOLD_MS`].
const SWIPE_SLOP: f64 = 8.0;
/// Movement that starts the drag, after it. More than a swipe's, so a
/// finger that shakes while it lifts off a menu doesn't drag (Android's
/// launcher has the same distance for an icon with its menu open).
const DRAG_SLOP: f64 = 16.0;
/// The long press may still be opening a menu until this long after the
/// finger went down (Firefox on a Lenovo P11: 680 to 710 ms).
const MENU_DUE_MS: u32 = 900;
/// How long the app gets to close its menu.
const MENU_CLOSE_MS: u32 = 400;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Finger {
    /// Not far enough to mean anything.
    Resting,
    Swipes,
    Drags,
}

/// What a finger that is `dx`, `dy` away from where it went down `held_ms`
/// ago is doing. Asked on every move until it isn't resting.
pub fn finger(dx: f64, dy: f64, held_ms: u32) -> Finger {
    let moved = dx.hypot(dy);
    if held_ms >= HOLD_MS {
        if moved > DRAG_SLOP { Finger::Drags } else { Finger::Resting }
    } else if moved > SWIPE_SLOP {
        Finger::Swipes
    } else {
        Finger::Resting
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Step {
    Wait,
    CloseMenu,
    /// Press the mouse button.
    Press,
}

/// Gets the menu the long press opened out of the way before the button is
/// pressed: with it open, the press would only close it.
#[derive(Default)]
pub struct Start {
    /// When the menu was told to close, and how many there were.
    closing: Option<(u32, usize)>,
}

impl Start {
    /// What to do `held_ms` after the finger went down, with `menus` open
    /// that weren't then.
    pub fn step(&mut self, held_ms: u32, menus: usize) -> Step {
        match self.closing {
            Some((since, before)) if menus >= before && held_ms.saturating_sub(since) < MENU_CLOSE_MS => Step::Wait,
            Some(_) => Step::Press,
            None if menus > 0 => {
                self.closing = Some((held_ms, menus));
                Step::CloseMenu
            }
            None if held_ms < MENU_DUE_MS => Step::Wait,
            None => Step::Press,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_quick_move_is_a_swipe() {
        assert_eq!(finger(3.0, 4.0, 100), Finger::Resting);
        assert_eq!(finger(0.0, -9.0, 100), Finger::Swipes);
        assert_eq!(finger(40.0, 0.0, 499), Finger::Swipes);
    }

    #[test]
    fn a_move_after_a_rest_drags() {
        assert_eq!(finger(0.0, 0.0, 5000), Finger::Resting);
        assert_eq!(finger(12.0, 0.0, 500), Finger::Resting);
        assert_eq!(finger(12.0, 12.0, 500), Finger::Drags);
    }

    #[test]
    fn no_menu_presses_once_none_is_due() {
        let mut start = Start::default();
        assert_eq!(start.step(520, 0), Step::Wait);
        assert_eq!(start.step(899, 0), Step::Wait);
        assert_eq!(start.step(900, 0), Step::Press);
        assert_eq!(Start::default().step(2000, 0), Step::Press);
    }

    #[test]
    fn an_open_menu_is_closed_first() {
        let mut start = Start::default();
        assert_eq!(start.step(900, 1), Step::CloseMenu);
        assert_eq!(start.step(910, 1), Step::Wait);
        assert_eq!(start.step(950, 0), Step::Press);
    }

    #[test]
    fn a_menu_that_opens_late_is_closed_too() {
        let mut start = Start::default();
        assert_eq!(start.step(520, 0), Step::Wait);
        assert_eq!(start.step(600, 1), Step::CloseMenu);
        assert_eq!(start.step(620, 0), Step::Press);
    }

    #[test]
    fn other_popups_do_not_hold_up_the_drag() {
        // A tooltip next to the menu stays open.
        let mut start = Start::default();
        assert_eq!(start.step(900, 2), Step::CloseMenu);
        assert_eq!(start.step(910, 2), Step::Wait);
        assert_eq!(start.step(930, 1), Step::Press);
    }

    #[test]
    fn a_menu_that_stays_open_does_not_block_the_drag() {
        let mut start = Start::default();
        assert_eq!(start.step(900, 1), Step::CloseMenu);
        assert_eq!(start.step(1299, 1), Step::Wait);
        assert_eq!(start.step(1300, 1), Step::Press);
    }
}
