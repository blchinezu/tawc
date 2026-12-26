//! IBus and the keyboard button (notes/text-input.md "IBus", "Keyboard
//! button"): typing into X11 programs, which have no Wayland text input.
//!
//! The client is `x11-debug-app`, an IBus client the way Qt's plugin is
//! one: a context whose focus follows its text field, every key offered to
//! IBus first. Input goes in as in `text_input.rs`: only through Android's
//! own ways, and only what the program sees is checked.

use std::thread;
use std::time::{Duration, Instant};

use tawc_integration::debug_app::DebugApp;
use tawc_integration::helpers::{assert_compositor_clean, test_init, wait_for_keyboard_shown, TIMEOUT};
use tawc_integration::{adb, rootfs, GraphicsBackend};

/// Keyboard input has nothing to do with buffers: the most portable one.
const BACKEND: GraphicsBackend = GraphicsBackend::Cpu;

/// The first X11 program starts Xwayland.
const START_TIMEOUT: Duration = Duration::from_secs(15);

const KEYCODE_ENTER: u32 = 66;
const KEYCODE_F2: u32 = 132;
const KEYCODE_F3: u32 = 133;

/// A session bus for this test's programs, which tests don't have
/// otherwise. Gone at the end, also of a test that failed.
struct SessionBus;

impl SessionBus {
    fn start() -> Self {
        adb::set_session_bus(true).expect("turn the session bus on");
        SessionBus
    }
}

impl Drop for SessionBus {
    fn drop(&mut self) {
        let _ = adb::set_session_bus(false);
    }
}

/// Runs `x11-debug-app <mode>` with a session bus, once its window has the
/// focus.
fn with_app(mode: &str, run: impl FnOnce(&DebugApp)) {
    test_init();
    let _bus = SessionBus::start();
    let bin = rootfs::ensure_x11_debug_app().expect("build x11-debug-app");
    let mut app = DebugApp::start(BACKEND, &bin, mode, "DISPLAY=:0").expect("start x11-debug-app");
    app.wait_ready().expect("x11-debug-app did not map its window");
    app.wait_for("FOCUSED", START_TIMEOUT)
        .expect("the window did not get the focus");
    run(&app);
    app.stop().expect("x11-debug-app crashed or failed to stop cleanly");
    assert_compositor_clean();
}

/// The same with a text field, once the keyboard is up for it.
fn with_text_field(run: impl FnOnce(&DebugApp)) {
    with_app("ibus field", |app| {
        app.wait_for("FOCUS_IN", TIMEOUT).expect("no FocusIn");
        wait_for_keyboard_shown(TIMEOUT);
        run(app);
    });
}

/// Every line with one of `tags` so far, in order.
fn seen(app: &DebugApp, tags: &[&str]) -> Vec<String> {
    app.lines()
        .into_iter()
        .filter(|l| tags.contains(&l.split(':').next().unwrap_or("")))
        .collect()
}

/// The button comes a moment after the window, or two seconds later for a
/// program that has no input method at all.
fn tap_keyboard_button() {
    let deadline = Instant::now() + START_TIMEOUT;
    while let Err(e) = adb::tap_keyboard_button() {
        assert!(Instant::now() < deadline, "no keyboard button: {e}");
        thread::sleep(Duration::from_millis(100));
    }
    wait_for_keyboard_shown(TIMEOUT);
}

#[test]
fn test_ibus_text_and_preedit() {
    with_text_field(|app| {
        adb::ic_commit_text("hello ").expect("commit 'hello '");
        app.wait_for_tag_value("COMMIT", "hello ", TIMEOUT).expect("CommitText");

        // Not ASCII: IBus counts characters, not bytes.
        adb::ic_set_composing_text("țară").expect("compose");
        app.wait_for_preedit("țară", TIMEOUT).expect("UpdatePreeditText");
        app.wait_for_tag_value("PREEDIT_CURSOR", "4", TIMEOUT)
            .expect("the cursor after the word");
        adb::ic_finish_composing().expect("finish composing");
        app.wait_for_tag_value("COMMIT", "țară", TIMEOUT)
            .expect("the composed word's CommitText");
        app.wait_for_preedit("", TIMEOUT).expect("an empty preedit at the end");

        assert_eq!(app.count_with_tag("COMMIT"), 2, "text came twice: {:?}", app.lines());
        assert_eq!(app.count_with_tag("KEY"), 0, "text came as keys too: {:?}", app.lines());
    });
}

/// An IBus program tells TAWC nothing about its text, so the keyboard may
/// not replace any of it: the program would lose something else.
#[test]
fn test_ibus_replacing_text_is_refused() {
    with_text_field(|app| {
        adb::ic_commit_text("helo").expect("commit 'helo'");
        app.wait_for_tag_value("COMMIT", "helo", TIMEOUT).expect("CommitText");
        let output = adb::ic_replace_text_raw(0, 4, "hello").expect("run ic-replace-text");
        assert!(!output.status.success(), "a replacement was accepted");

        // Deleting works, by the key.
        adb::ic_delete_surrounding_text(1, 0).expect("delete one character");
        app.wait_for_tag_value("KEY", "BackSpace", TIMEOUT).expect("the Backspace key");
        assert_eq!(app.count_with_tag("DELETE_SURROUNDING"), 0, "{:?}", app.lines());
        assert_eq!(app.count_with_tag("COMMIT"), 1, "{:?}", app.lines());
    });
}

/// Text goes over D-Bus and keys through Xwayland. A word must be there
/// before the Enter typed after it.
#[test]
fn test_ibus_word_comes_before_enter() {
    with_text_field(|app| {
        const WORDS: usize = 15;
        let mut expected = Vec::new();
        for i in 0..WORDS {
            let word = format!("word{i}");
            adb::ic_commit_text(&word).expect("commit a word");
            adb::ic_send_key_event(KEYCODE_ENTER).expect("press Enter");
            expected.push(format!("COMMIT:{word}"));
            expected.push("KEY:Return".to_string());
        }
        app.wait_for_tag_count("KEY", WORDS, TIMEOUT).expect("every Enter");
        assert_eq!(seen(app, &["COMMIT", "KEY"]), expected);
    });
}

/// Qt says nothing when the focus moves to another of its windows, one
/// without a text field: text must not go on to the field left behind.
#[test]
fn test_ibus_focus_does_not_follow_to_another_window() {
    with_text_field(|app| {
        adb::ic_commit_text("one").expect("commit 'one'");
        app.wait_for_tag_value("COMMIT", "one", TIMEOUT).expect("CommitText");

        adb::hardware_key_press(KEYCODE_F2).expect("press F2");
        app.wait_for("SECOND_FOCUSED", START_TIMEOUT)
            .expect("the second window did not get the focus");
        // Refused, or accepted and dropped: both are fine.
        let _ = adb::ic_commit_text_raw("lost");
        thread::sleep(Duration::from_millis(500));
        assert_eq!(app.payloads_with_tag("COMMIT"), ["one"], "text went to the field left behind");

        adb::hardware_key_press(KEYCODE_F3).expect("press F3");
        app.wait_for_tag_count("FOCUS_IN", 2, TIMEOUT)
            .expect("the second FocusIn");
        wait_for_keyboard_shown(TIMEOUT);
        adb::ic_commit_text("two").expect("commit 'two'");
        app.wait_for_tag_value("COMMIT", "two", TIMEOUT)
            .expect("CommitText after FocusIn");
        assert_eq!(app.payloads_with_tag("COMMIT"), ["one", "two"]);
    });
}

/// What the keyboard button's keyboard types, in a program without a text
/// field TAWC knows of: every character as its keys.
fn types_as_keys(app: &DebugApp) {
    tap_keyboard_button();
    adb::ic_commit_text("Ab1!\n").expect("commit text");
    app.wait_for_tag_value("KEY", "Return", TIMEOUT).expect("the last key");
    assert_eq!(
        app.payloads_with_tag("KEY"),
        ["A", "b", "1", "exclam", "Return"],
        "{:?}",
        app.lines()
    );
    assert_eq!(app.count_with_tag("COMMIT"), 0, "{:?}", app.lines());
}

/// Qt keeps password fields from IBus.
#[test]
fn test_keyboard_button_types_into_password_field() {
    with_app("ibus password", types_as_keys);
}

/// A program without any input method, such as xterm.
#[test]
fn test_keyboard_button_types_into_plain_x11_window() {
    with_app("keys", types_as_keys);
}
