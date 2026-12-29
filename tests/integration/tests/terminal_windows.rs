//! Terminal windows (notes/terminal.md "Windows"): one per tile, brought
//! forward by another tap, closed by `exit` or with their card.

use std::time::{Duration, Instant};

use tawc_integration::adb;
use tawc_integration::helpers::{show_home_apps, terminal_run, test_init, wait_terminal_shell};

const TERM: &str = "tawc:term";

/// Wait until the windows are as `want` says, and return them.
fn wait_windows(what: &str, want: impl Fn(&[String]) -> bool) -> Vec<String> {
    let deadline = Instant::now() + Duration::from_secs(10);
    loop {
        let windows = adb::terminal_windows().expect("terminal-windows");
        if want(&windows) {
            return windows;
        }
        assert!(Instant::now() < deadline, "timed out waiting for {what}: {windows:?}");
        std::thread::sleep(Duration::from_millis(100));
    }
}

fn shown(line: &str) -> bool {
    line.ends_with("visible:true") && !line.contains("pid:0 ")
}

fn wait_focus() {
    let deadline = Instant::now() + Duration::from_secs(10);
    loop {
        let out = adb::shell("dumpsys window | grep mCurrentFocus").expect("dumpsys window");
        if String::from_utf8_lossy(&out.stdout).contains("TerminalActivity") {
            return;
        }
        assert!(Instant::now() < deadline, "no terminal window got focus");
        std::thread::sleep(Duration::from_millis(100));
    }
}

/// The task of the terminal window in front.
fn front_task() -> String {
    let out = adb::shell("dumpsys activity activities | grep topResumedActivity").expect("dumpsys activity");
    let line = String::from_utf8_lossy(&out.stdout).into_owned();
    assert!(line.contains("TerminalActivity"), "not a terminal in front: {line}");
    line.split_whitespace()
        .filter_map(|w| w.strip_prefix('t'))
        .map(|w| w.trim_end_matches('}'))
        .find(|w| !w.is_empty() && w.chars().all(|c| c.is_ascii_digit()))
        .unwrap_or_else(|| panic!("no task in {line}"))
        .to_string()
}

#[test]
fn test_terminal_windows() {
    test_init();
    show_home_apps();
    adb::terminal_open(TERM, false).expect("terminal-open");
    let first = wait_windows("the first window", |w| w.len() == 1 && shown(&w[0]))[0].clone();
    wait_focus();
    wait_terminal_shell();
    let reasons = adb::session_state().expect("session-state");
    assert!(reasons.iter().any(|r| r.starts_with("terminal ")), "terminal holds no session reason: {reasons:?}");

    // Another tap brings it forward instead of opening a second one.
    show_home_apps();
    wait_windows("the first to go behind", |w| w.len() == 1 && w[0].ends_with("visible:false"));
    adb::terminal_open(TERM, false).expect("terminal-open");
    let again = wait_windows("the first to come back", |w| w.iter().any(|l| shown(l)));
    assert_eq!(again, [first.clone()]);

    // New window; swiping its card away closes that one only.
    adb::terminal_open(TERM, true).expect("terminal-open");
    wait_windows("the second window", |w| w.len() == 2 && shown(&w[1]));
    wait_focus();
    wait_terminal_shell();
    adb::shell(&format!("am stack remove {}", front_task())).expect("remove task");
    let left = wait_windows("the second to close", |w| w.len() == 1);
    assert_eq!(left[0].split(' ').next(), first.split(' ').next());

    // `exit` closes the window.
    adb::terminal_open(TERM, false).expect("terminal-open");
    wait_windows("the first to come back", |w| w.len() == 1 && shown(&w[0]));
    wait_focus();
    terminal_run("exit");
    wait_windows("the first to close", |w| w.is_empty());
    let reasons = adb::session_state().expect("session-state");
    assert!(!reasons.iter().any(|r| r.starts_with("terminal ")), "closed shell still holds: {reasons:?}");
    show_home_apps();
}
