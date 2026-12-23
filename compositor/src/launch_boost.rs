//! Launch boost: a program started from the launcher runs on the device's
//! faster cores for its first seconds, then gets every core back.
//!
//! Android puts a starting app's threads on the fast cores itself. Guest
//! processes get no such help: their start-up work lands on the little
//! cores, where each system call through tawcroot costs about five times
//! as much. Measured on a Lenovo Tab P11 Pro Gen 2: Firefox's first paint
//! about 0.2 s sooner.
//!
//! Trial switch: `touch /usr/share/tawc/launch-boost.off`.

use std::time::Duration;

use log::info;

use crate::app_control::{boost_session, fast_cores};

const OFF_FILE: &str = "launch-boost.off";
const BOOST: Duration = Duration::from_secs(5);

/// A launch's session is known: boost it. Off the event loop; a browser
/// ends up with a few hundred threads to release.
pub fn start(sid: i32) {
    let Some(mask) = fast_cores() else { return };
    if std::path::Path::new(&crate::app_paths::get().share_dir).join(OFF_FILE).exists() {
        return;
    }
    let spawned = std::thread::Builder::new().name("tawc-launch-boost".into()).spawn(move || {
        let threads = boost_session(sid, mask, false);
        info!("launch boost: session {sid}, {threads} threads on the fast cores");
        std::thread::sleep(BOOST);
        let threads = boost_session(sid, mask, true);
        info!("launch boost: session {sid} released, {threads} threads");
    });
    if let Err(e) = spawned {
        log::warn!("launch boost: no thread: {e}");
    }
}
