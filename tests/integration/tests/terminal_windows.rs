//! Terminal windows (notes/terminal.md "Windows"): one per tile, brought
//! forward by another tap, closed by `exit` or with their card.

use tawc_integration::adb;
use tawc_integration::helpers::{
    front_terminal_task, show_home_apps, terminal_run, test_init, wait_android_focus, wait_terminal_shell,
    wait_terminal_windows as wait_windows, TERM,
};

fn shown(line: &str) -> bool {
    line.ends_with("visible:true") && !line.contains("pid:0 ")
}

#[test]
fn test_terminal_windows() {
    test_init();
    show_home_apps();
    adb::terminal_open(TERM, false).expect("terminal-open");
    let first = wait_windows("the first window", |w| w.len() == 1 && shown(&w[0]))[0].clone();
    wait_android_focus("TerminalActivity");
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
    wait_android_focus("TerminalActivity");
    wait_terminal_shell();
    adb::shell(&format!("am stack remove {}", front_terminal_task())).expect("remove task");
    let left = wait_windows("the second to close", |w| w.len() == 1);
    assert_eq!(left[0].split(' ').next(), first.split(' ').next());

    // `exit` closes the window.
    adb::terminal_open(TERM, false).expect("terminal-open");
    wait_windows("the first to come back", |w| w.len() == 1 && shown(&w[0]));
    wait_android_focus("TerminalActivity");
    terminal_run("exit");
    wait_windows("the first to close", |w| w.is_empty());
    let reasons = adb::session_state().expect("session-state");
    assert!(!reasons.iter().any(|r| r.starts_with("terminal ")), "closed shell still holds: {reasons:?}");
    show_home_apps();
}
