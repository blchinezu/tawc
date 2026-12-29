//! The order in which an Activity's windows are asked to close: a dialog
//! before the window it belongs to, as a person would do it. LibreOffice
//! asked for both at once closes both, but refuses to end while the dialog
//! is still there and never tries again.

/// A window and the one it is a dialog of.
pub type Open<Id> = (Id, Option<Id>);

pub struct CloseOrder<Id> {
    asked: Vec<Id>,
    waiting: Vec<Id>,
}

impl<Id: Clone + PartialEq> CloseOrder<Id> {
    /// Windows that open later, a question for example, are left alone.
    pub fn new(open: &[Open<Id>]) -> Self {
        Self { asked: Vec::new(), waiting: open.iter().map(|(id, _)| id.clone()).collect() }
    }

    /// Those whose turn it is, with `open` being what is still there.
    pub fn next(&mut self, open: &[Open<Id>]) -> Vec<Id> {
        let is_open = |id: &Id| open.iter().any(|(other, _)| other == id);
        self.asked.retain(is_open);
        self.waiting.retain(is_open);
        let ours: Vec<Id> = self.asked.iter().chain(&self.waiting).cloned().collect();
        let has_dialog = |id: &Id| {
            open.iter().any(|(other, parent)| parent.as_ref() == Some(id) && other != id && ours.contains(other))
        };
        let (later, now): (Vec<Id>, Vec<Id>) = std::mem::take(&mut self.waiting).into_iter().partition(has_dialog);
        self.waiting = later;
        if now.is_empty() && self.asked.is_empty() {
            // Each other's dialogs.
            return self.rest();
        }
        self.asked.extend(now.iter().cloned());
        now
    }

    /// All others at once: their dialogs had their time.
    pub fn rest(&mut self) -> Vec<Id> {
        let rest = std::mem::take(&mut self.waiting);
        self.asked.extend(rest.iter().cloned());
        rest
    }

    pub fn is_waiting(&self) -> bool {
        !self.waiting.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MAIN: Open<u8> = (1, None);
    const DIALOG: Open<u8> = (2, Some(1));
    const ITS_DIALOG: Open<u8> = (3, Some(2));

    #[test]
    fn windows_without_dialogs_go_at_once() {
        let open = [MAIN, (5, None)];
        let mut order = CloseOrder::new(&open);
        assert_eq!(order.next(&open), [1, 5]);
        assert!(!order.is_waiting());
        assert!(order.next(&open).is_empty());
    }

    #[test]
    fn a_window_waits_for_its_dialogs() {
        let mut order = CloseOrder::new(&[MAIN, DIALOG, ITS_DIALOG]);
        assert_eq!(order.next(&[MAIN, DIALOG, ITS_DIALOG]), [3]);
        assert!(order.next(&[MAIN, DIALOG, ITS_DIALOG]).is_empty());
        assert_eq!(order.next(&[MAIN, DIALOG]), [2]);
        assert_eq!(order.next(&[MAIN]), [1]);
        assert!(!order.is_waiting());
    }

    #[test]
    fn a_new_question_is_not_answered_and_holds_nothing_up() {
        let mut order = CloseOrder::new(&[MAIN, DIALOG]);
        assert_eq!(order.next(&[MAIN, DIALOG]), [2]);
        assert_eq!(order.next(&[MAIN, (9, Some(1))]), [1]);
        assert!(order.next(&[MAIN, (9, Some(1))]).is_empty());
    }

    #[test]
    fn a_dialog_that_stays_does_not_keep_the_rest() {
        let mut order = CloseOrder::new(&[MAIN, DIALOG]);
        order.next(&[MAIN, DIALOG]);
        assert!(order.is_waiting());
        assert_eq!(order.rest(), [1]);
        assert!(!order.is_waiting());
    }

    #[test]
    fn a_parent_elsewhere_or_a_circle_blocks_nothing() {
        let open = [(4, Some(8))];
        assert_eq!(CloseOrder::new(&open).next(&open), [4]);
        let circle = [(1, Some(2)), (2, Some(1))];
        assert_eq!(CloseOrder::new(&circle).next(&circle), [1, 2]);
    }
}
