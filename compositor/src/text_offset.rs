//! Offsets into a client's text. Clients count UTF-8 bytes, Android counts
//! UTF-16 units, and a client's offset may point past the end or into the
//! middle of a character. Plain std so it is host-testable:
//! `rustc --edition 2021 --test compositor/src/text_offset.rs`.

/// `offset` as a place where `text` can be cut: at most its length, and
/// moved back to the start of the character it points into. Every offset
/// that comes from a client goes through here before it slices.
pub fn char_floor(text: &str, offset: usize) -> usize {
    let mut at = offset.min(text.len());
    while !text.is_char_boundary(at) {
        at -= 1;
    }
    at
}

/// UTF-16 units in `text` before the UTF-8 byte `offset`.
pub fn utf16_before(text: &str, offset: usize) -> usize {
    text[..char_floor(text, offset)].chars().map(char::len_utf16).sum()
}

/// UTF-8 bytes of the `before` and `after` UTF-16 units around the byte
/// offset `cursor`. A surrogate pair is never split: units that don't
/// cover a whole character don't count.
pub fn bytes_around(text: &str, cursor: usize, before: u32, after: u32) -> (u32, u32) {
    let (head, tail) = text.split_at(char_floor(text, cursor));
    (bytes_of(head.chars().rev(), before), bytes_of(tail.chars(), after))
}

fn bytes_of(chars: impl Iterator<Item = char>, units: u32) -> u32 {
    let (mut left, mut bytes) = (units as usize, 0);
    for c in chars {
        if left < c.len_utf16() {
            break;
        }
        left -= c.len_utf16();
        bytes += c.len_utf8();
    }
    bytes as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn floor_accepts_any_offset() {
        for text in ["", "abc", "ä", "aäb", "日本", "a😀b", "e\u{301}", "👨‍👩‍👧"] {
            for offset in (0..text.len() + 3).chain([usize::MAX, i32::MAX as usize]) {
                let at = char_floor(text, offset);
                assert!(text.is_char_boundary(at) && at <= offset, "{text:?} {offset}");
                assert!(offset.min(text.len()) - at < 4, "{text:?} {offset}");
                let _ = utf16_before(text, offset);
                let _ = bytes_around(text, offset, 1, 1);
            }
        }
    }

    #[test]
    fn inside_a_character_counts_as_its_start() {
        assert_eq!((0..=2).map(|o| utf16_before("ä", o)).collect::<Vec<_>>(), [0, 0, 1]);
        assert_eq!((0..=4).map(|o| utf16_before("😀", o)).collect::<Vec<_>>(), [0, 0, 0, 0, 2]);
        assert_eq!(utf16_before("aä", 2), 1);
    }

    #[test]
    fn past_the_end_is_the_end() {
        assert_eq!(char_floor("aä", 99), 3);
        assert_eq!(utf16_before("a😀", 99), 3);
        assert_eq!(bytes_around("aä", 99, 1, 1), (2, 0));
    }

    #[test]
    fn units_become_bytes() {
        assert_eq!(bytes_around("hello", 2, 1, 2), (1, 2));
        // "aä|😀b"
        assert_eq!(bytes_around("aä😀b", 3, 1, 2), (2, 4));
        assert_eq!(bytes_around("aä😀b", 3, 2, 3), (3, 5));
        assert_eq!(bytes_around("aä😀b", 7, 2, 0), (4, 0));
        assert_eq!(bytes_around("aä😀b", 3, 0, 0), (0, 0));
        // More than there is.
        assert_eq!(bytes_around("aä😀b", 3, 50, u32::MAX), (3, 5));
    }

    #[test]
    fn half_an_emoji_is_not_deleted() {
        assert_eq!(bytes_around("😀", 4, 1, 0), (0, 0));
        assert_eq!(bytes_around("😀", 0, 0, 1), (0, 0));
        // A cursor inside it: nothing before, all of it after.
        assert_eq!(bytes_around("😀", 2, 2, 2), (0, 4));
    }
}
