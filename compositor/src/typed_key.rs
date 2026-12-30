//! Keys that a program types into another program's window, through the
//! app's RemoteDesktop portal (notes/shortcuts.md). Programs name them by
//! keysym, what the key gives; here is which key gives it on TAWC's US
//! layout.

/// What came of one. The values are `WindowTarget`'s (Kotlin).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Typed {
    Done = 0,
    /// The window doesn't have the keyboard.
    NotInFront = 1,
    /// No key gives this, and it isn't a character.
    NoKey = 2,
    /// No key gives this character, and no text field takes it as text.
    NoTextField = 3,
}

#[derive(Clone, Copy, Debug)]
pub enum TypedKey {
    Symbol(u32),
    /// An evdev code.
    Code(u32),
}

const LEFT_SHIFT: u32 = 42;

/// By evdev code, plain and with Shift.
const CHARACTERS: [(u32, &[u8; 2]); 48] = [
    (2, b"1!"), (3, b"2@"), (4, b"3#"), (5, b"4$"), (6, b"5%"), (7, b"6^"),
    (8, b"7&"), (9, b"8*"), (10, b"9("), (11, b"0)"), (12, b"-_"), (13, b"=+"),
    (16, b"qQ"), (17, b"wW"), (18, b"eE"), (19, b"rR"), (20, b"tT"), (21, b"yY"),
    (22, b"uU"), (23, b"iI"), (24, b"oO"), (25, b"pP"), (26, b"[{"), (27, b"]}"),
    (30, b"aA"), (31, b"sS"), (32, b"dD"), (33, b"fF"), (34, b"gG"), (35, b"hH"),
    (36, b"jJ"), (37, b"kK"), (38, b"lL"), (39, b";:"), (40, b"'\""), (41, b"`~"),
    (43, b"\\|"), (44, b"zZ"), (45, b"xX"), (46, b"cC"), (47, b"vV"), (48, b"bB"),
    (49, b"nN"), (50, b"mM"), (51, b",<"), (52, b".>"), (53, b"/?"), (57, b"  "),
];

/// By keysym; the values are `xkbcommon-keysyms.h`'s and
/// `input-event-codes.h`'s.
const NAMED: [(u32, u32); 27] = [
    (0xff08, 14),  // BackSpace
    (0xff09, 15),  // Tab
    (0xff0d, 28),  // Return
    (0xff13, 119), // Pause
    (0xff14, 70),  // Scroll_Lock
    (0xff1b, 1),   // Escape
    (0xff50, 102), // Home
    (0xff51, 105), // Left
    (0xff52, 103), // Up
    (0xff53, 106), // Right
    (0xff54, 108), // Down
    (0xff55, 104), // Page_Up
    (0xff56, 109), // Page_Down
    (0xff57, 107), // End
    (0xff61, 99),  // Print
    (0xff63, 110), // Insert
    (0xff67, 127), // Menu
    (0xff6a, 138), // Help
    (0xff6b, 119), // Break
    (0xff7f, 69),  // Num_Lock
    (0xff8d, 96),  // KP_Enter
    (0xffe5, 58),  // Caps_Lock
    (0xffc8, 87),  // F11
    (0xffc9, 88),  // F12
    (0xfe20, 15),  // ISO_Left_Tab
    (0xffff, 111), // Delete
    (0xfe03, 100), // ISO_Level3_Shift
];

/// The evdev code of a modifier's keysym: these stay down until released.
pub fn modifier(keysym: u32) -> Option<u32> {
    Some(match keysym {
        0xffe1 => LEFT_SHIFT,
        0xffe2 => 54,           // Shift_R
        0xffe3 => 29,           // Control_L
        0xffe4 => 97,           // Control_R
        0xffe9 => 56,           // Alt_L
        0xffea => 100,          // Alt_R
        0xffe7 | 0xffeb => 125, // Meta_L, Super_L
        0xffe8 | 0xffec => 126, // Meta_R, Super_R
        _ => return None,
    })
}

/// The key that gives `keysym`, and the Shift that has to go with it.
pub fn key_for(keysym: u32, shift_down: bool, caps_lock: bool) -> Option<(u32, Option<u32>)> {
    if let Some((_, code)) = NAMED.iter().find(|(sym, _)| *sym == keysym) {
        return Some((*code, None));
    }
    // F1 to F10
    if (0xffbe..=0xffc7).contains(&keysym) {
        return Some((keysym - 0xffbe + 59, None));
    }
    let ch = u8::try_from(keysym).ok()?;
    let (code, pair) = CHARACTERS.iter().find(|(_, pair)| pair.contains(&ch))?;
    let mut shifted = pair[0] != ch;
    if caps_lock && ch.is_ascii_alphabetic() {
        shifted = !shifted;
    }
    Some((*code, (shifted && !shift_down).then_some(LEFT_SHIFT)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_ascii_character_has_its_key() {
        for ch in b' '..=b'~' {
            let (code, shift) = key_for(ch as u32, false, false).unwrap_or_else(|| panic!("{}", ch as char));
            let pair = CHARACTERS.iter().find(|(c, _)| *c == code).unwrap().1;
            assert_eq!(pair[shift.is_some() as usize], ch);
        }
    }

    #[test]
    fn shift_is_added_where_it_is_missing() {
        assert_eq!(key_for('a' as u32, false, false), Some((30, None)));
        assert_eq!(key_for('A' as u32, false, false), Some((30, Some(42))));
        assert_eq!(key_for('A' as u32, true, false), Some((30, None)));
        assert_eq!(key_for('!' as u32, false, false), Some((2, Some(42))));
    }

    #[test]
    fn caps_lock_turns_letters_only() {
        assert_eq!(key_for('a' as u32, false, true), Some((30, Some(42))));
        assert_eq!(key_for('A' as u32, false, true), Some((30, None)));
        assert_eq!(key_for('1' as u32, false, true), Some((2, None)));
        assert_eq!(key_for('_' as u32, false, true), Some((12, Some(42))));
    }

    #[test]
    fn named_keys() {
        assert_eq!(key_for(0xff0d, false, false), Some((28, None)));
        assert_eq!(key_for(0xff09, true, false), Some((15, None)));
        assert_eq!(key_for(0xffbe, false, false), Some((59, None)));
        assert_eq!(key_for(0xffc7, false, false), Some((68, None)));
        assert_eq!(key_for(0xffc8, false, false), Some((87, None)));
        assert_eq!(modifier(0xffe3), Some(29));
        assert_eq!(modifier('a' as u32), None);
    }

    #[test]
    fn others_have_none() {
        for keysym in [0xe9, 0x20ac, 0x1000416, 0xffbe + 20, 0] {
            assert_eq!(key_for(keysym, false, false), None);
        }
    }
}
