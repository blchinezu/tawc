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

use std::sync::OnceLock;
use std::time::Duration;

use log::info;

use crate::launch::session_of;

const OFF_FILE: &str = "launch-boost.off";
const BOOST: Duration = Duration::from_secs(5);
const ALL_CORES: u64 = u64::MAX;

/// Per-core relative speed: `cpu_capacity`, else the top frequency.
fn core_speeds() -> Vec<(u32, u64)> {
    let read = |cpu: u32, file: &str| -> Option<u64> {
        std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{cpu}/{file}"))
            .ok()?
            .trim()
            .parse()
            .ok()
    };
    for file in ["cpu_capacity", "cpufreq/cpuinfo_max_freq"] {
        let speeds: Vec<(u32, u64)> = (0..64).filter_map(|cpu| Some((cpu, read(cpu, file)?))).collect();
        if !speeds.is_empty() {
            return speeds;
        }
    }
    Vec::new()
}

/// Every core faster than the slowest class, or `None` if there is only
/// one class.
fn mask_of(speeds: &[(u32, u64)]) -> Option<u64> {
    let slowest = speeds.iter().map(|(_, s)| *s).min()?;
    let mask = speeds
        .iter()
        .filter(|(_, s)| *s > slowest)
        .fold(0u64, |m, (cpu, _)| m | 1 << cpu);
    (mask != 0).then_some(mask)
}

fn fast_mask() -> Option<u64> {
    static MASK: OnceLock<Option<u64>> = OnceLock::new();
    *MASK.get_or_init(|| mask_of(&core_speeds()))
}

/// Set the affinity of every thread of every process in session `sid`.
/// Returns how many threads took it.
fn set_session_affinity(sid: i32, mask: u64) -> usize {
    let ids = |dir: &str| -> Vec<i32> {
        std::fs::read_dir(dir)
            .map(|d| d.flatten().filter_map(|e| e.file_name().to_str()?.parse().ok()).collect())
            .unwrap_or_default()
    };
    let mut count = 0;
    // Twice: the second pass catches what a not yet visited thread
    // spawned during the first. Later ones inherit the mask.
    for _ in 0..2 {
        count = 0;
        for pid in ids("/proc") {
            if session_of(pid) != Some(sid) {
                continue;
            }
            for tid in ids(&format!("/proc/{pid}/task")) {
                // SAFETY: the kernel reads 8 bytes of mask from a live u64.
                let ok = unsafe {
                    libc::sched_setaffinity(tid, std::mem::size_of::<u64>(), &mask as *const u64 as *const libc::cpu_set_t)
                };
                if ok == 0 {
                    count += 1;
                }
            }
        }
    }
    count
}

/// A launch's session is known: boost it. Off the event loop; a browser
/// ends up with a few hundred threads to release.
pub fn start(sid: i32) {
    let Some(mask) = fast_mask() else { return };
    if std::path::Path::new(&crate::app_paths::get().share_dir).join(OFF_FILE).exists() {
        return;
    }
    let spawned = std::thread::Builder::new().name("tawc-launch-boost".into()).spawn(move || {
        let threads = set_session_affinity(sid, mask);
        info!("launch boost: session {sid}, {threads} threads on the fast cores");
        std::thread::sleep(BOOST);
        let threads = set_session_affinity(sid, ALL_CORES);
        info!("launch boost: session {sid} released, {threads} threads");
    });
    if let Err(e) = spawned {
        log::warn!("launch boost: no thread: {e}");
    }
}

#[cfg(test)]
mod tests {
    use super::mask_of;

    #[test]
    fn fast_mask_skips_the_slowest_class() {
        let speeds: Vec<(u32, u64)> =
            [241, 241, 241, 241, 917, 917, 917, 1024].iter().enumerate().map(|(i, s)| (i as u32, *s)).collect();
        assert_eq!(mask_of(&speeds), Some(0xf0));
    }

    #[test]
    fn one_class_has_no_fast_mask() {
        assert_eq!(mask_of(&[(0, 1024), (1, 1024)]), None);
        assert_eq!(mask_of(&[]), None);
    }
}
