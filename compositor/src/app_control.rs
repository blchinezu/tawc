//! Pausing, slowing down and looking into a Linux app's processes, for
//! `battery/AppPower.kt`, which decides when (notes/battery.md). Guests run
//! under TAWC's own uid, so plain signals, priorities and core masks do it.

use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader};
use std::path::Path;
use std::sync::atomic::AtomicI32;
use std::sync::{Mutex, MutexGuard, OnceLock};

use crate::app_group::{self, Proc};

/// Keep in sync with `AppControl` in `battery/AppPower.kt`.
pub const PAUSE: i32 = 0;
pub const RESUME: i32 = 1;
pub const TERMINATE: i32 = 2;
pub const KILL: i32 = 3;

const SLOW_NICE: i32 = 19;
const ALL_CORES: u64 = u64::MAX;

/// Processes stopped by [`signal`], with the app they were stopped for.
#[derive(Default)]
struct Paused {
    roots: Vec<i32>,
    sids: Vec<i32>,
    pids: HashSet<i32>,
}

static PAUSED: Mutex<Option<Vec<Paused>>> = Mutex::new(None);
/// Slowed threads' own priorities, where they had one.
static NICE: Mutex<Option<HashMap<i32, i32>>> = Mutex::new(None);

/// The process behind the clipboard while an X11 program owns it, or 0.
pub static X11_SELECTION_OWNER: AtomicI32 = AtomicI32::new(0);

fn locked<T: Default>(m: &'static Mutex<Option<T>>) -> MutexGuard<'static, Option<T>> {
    let mut guard = m.lock().unwrap_or_else(|e| e.into_inner());
    guard.get_or_insert_with(T::default);
    guard
}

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

/// The slowest class of cores and all the others, or `None` if there is
/// only one class.
fn split_cores(speeds: &[(u32, u64)]) -> Option<(u64, u64)> {
    let slowest = speeds.iter().map(|(_, s)| *s).min()?;
    let mask = |slow: bool| {
        speeds.iter().filter(|(_, s)| (*s == slowest) == slow).fold(0u64, |m, (cpu, _)| m | 1 << cpu)
    };
    let (slow, fast) = (mask(true), mask(false));
    (fast != 0).then_some((slow, fast))
}

fn cores() -> Option<(u64, u64)> {
    static CORES: OnceLock<Option<(u64, u64)>> = OnceLock::new();
    *CORES.get_or_init(|| split_cores(&core_speeds()))
}

pub fn fast_cores() -> Option<u64> {
    cores().map(|(_, fast)| fast)
}

fn threads(pid: i32) -> Vec<i32> {
    std::fs::read_dir(format!("/proc/{pid}/task"))
        .map(|d| d.flatten().filter_map(|e| e.file_name().to_str()?.parse().ok()).collect())
        .unwrap_or_default()
}

fn affinity(tid: i32) -> Option<u64> {
    let mut mask = 0u64;
    // SAFETY: the kernel writes at most 8 bytes into a live u64.
    let n = unsafe {
        libc::syscall(libc::SYS_sched_getaffinity, tid, std::mem::size_of::<u64>(), &mut mask as *mut u64)
    };
    (n > 0).then_some(mask)
}

fn set_affinity(tid: i32, mask: u64) -> bool {
    // SAFETY: the kernel reads 8 bytes of mask from a live u64.
    unsafe {
        libc::sched_setaffinity(tid, std::mem::size_of::<u64>(), &mask as *const u64 as *const libc::cpu_set_t) == 0
    }
}

fn nice(tid: i32) -> i32 {
    // The raw call returns 20 - nice, so it needs no errno check.
    // SAFETY: no memory is passed.
    let n = unsafe { libc::syscall(libc::SYS_getpriority, libc::PRIO_PROCESS, tid) };
    if n < 0 { 0 } else { 20 - n as i32 }
}

fn set_nice(tid: i32, nice: i32) {
    // SAFETY: no memory is passed.
    unsafe { libc::syscall(libc::SYS_setpriority, libc::PRIO_PROCESS, tid, nice) };
}

/// Put every thread of session `sid` on the cores in `mask`, or give those
/// still confined to it (`release`) all cores back: one that was slowed down
/// meanwhile stays slow. Returns how many threads it changed.
pub fn boost_session(sid: i32, mask: u64, release: bool) -> usize {
    let mut count = 0;
    // Twice: the second pass catches what a not yet visited thread
    // spawned during the first. Later ones inherit the mask.
    for _ in 0..2 {
        count = 0;
        for p in app_group::snapshot().iter().filter(|p| p.sid == sid) {
            for tid in threads(p.pid) {
                let ok = if release {
                    affinity(tid) == Some(mask) && set_affinity(tid, ALL_CORES)
                } else {
                    set_affinity(tid, mask)
                };
                count += ok as usize;
            }
        }
        if release {
            break;
        }
    }
    count
}

fn members(roots: &[i32], sids: &[i32]) -> Vec<Proc> {
    app_group::members(&app_group::snapshot(), roots, sids)
}

/// Sort windows' processes into apps, one per line: `roots;sids;tty`.
pub fn groups(windows: &[i32], services: &[i32]) -> String {
    // SAFETY: no memory is passed.
    let own_sid = unsafe { libc::getsid(0) };
    let list = |v: &[i32]| v.iter().map(i32::to_string).collect::<Vec<_>>().join(",");
    app_group::groups(&app_group::snapshot(), windows, services, own_sid)
        .iter()
        .map(|g| format!("{};{};{}", list(&g.roots), list(&g.sids), g.tty as i32))
        .collect::<Vec<_>>()
        .join("\n")
}

/// Returns how many processes got the signal.
pub fn signal(roots: &[i32], sids: &[i32], what: i32) -> usize {
    let send = |pid: i32, sig: i32| {
        // SAFETY: no memory is passed.
        unsafe { libc::kill(pid, sig) == 0 }
    };
    if what == PAUSE {
        let mut done = HashSet::new();
        // Until nothing new shows up: a process may fork before its turn.
        for _ in 0..4 {
            let before = done.len();
            for p in members(roots, sids) {
                if !done.contains(&p.pid) && send(p.pid, libc::SIGSTOP) {
                    done.insert(p.pid);
                }
            }
            if done.len() == before {
                break;
            }
        }
        let count = done.len();
        let paused = Paused { roots: roots.to_vec(), sids: sids.to_vec(), pids: done };
        locked(&PAUSED).as_mut().unwrap().push(paused);
        return count;
    }
    // Those stopped before anything else: finding out what belongs to the
    // app now takes a while, and what left it meanwhile isn't found.
    let mut stopped = HashSet::new();
    locked(&PAUSED).as_mut().unwrap().retain(|p| {
        let same = p.roots.iter().any(|r| roots.contains(r)) || p.sids.iter().any(|s| sids.contains(s));
        if same {
            stopped.extend(&p.pids);
        }
        !same
    });
    let mut count = 0;
    if what == RESUME {
        // To one that ended and whose pid is another of ours by now, it
        // means nothing.
        stopped.retain(|pid| send(*pid, libc::SIGCONT));
        count = stopped.len();
    }
    for p in members(roots, sids) {
        if what == RESUME && stopped.contains(&p.pid) {
            continue;
        }
        // A stopped process gets SIGTERM only once it continues.
        let ok = match what {
            RESUME => send(p.pid, libc::SIGCONT),
            TERMINATE => send(p.pid, libc::SIGTERM) && send(p.pid, libc::SIGCONT),
            KILL => send(p.pid, libc::SIGKILL),
            _ => false,
        };
        count += ok as usize;
    }
    if what == TERMINATE {
        stopped.iter().for_each(|pid| _ = send(*pid, libc::SIGCONT));
    }
    count
}

pub fn is_paused(pid: i32) -> bool {
    locked(&PAUSED).as_ref().unwrap().iter().any(|p| p.pids.contains(&pid))
}

/// Slow cores and the lowest priority, or back to what each thread had.
/// Returns how many threads it changed.
pub fn throttle(roots: &[i32], sids: &[i32], on: bool) -> usize {
    let slow = cores().map(|(slow, _)| slow);
    let mut guard = locked(&NICE);
    let saved = guard.as_mut().unwrap();
    let mut count = 0;
    // Twice, as in [`boost_session`].
    for _ in 0..2 {
        count = 0;
        for tid in members(roots, sids).iter().flat_map(|p| threads(p.pid)) {
            let now = nice(tid);
            let slowed = now == SLOW_NICE && slow.is_none_or(|slow| affinity(tid) == Some(slow));
            if on && !slowed {
                if now != 0 {
                    saved.insert(tid, now);
                }
                set_nice(tid, SLOW_NICE);
                if let Some(slow) = slow {
                    set_affinity(tid, slow);
                }
                count += 1;
            } else if !on && slowed {
                // Threads born slow have nothing saved.
                set_nice(tid, saved.remove(&tid).unwrap_or(0));
                if slow.is_some() {
                    set_affinity(tid, ALL_CORES);
                }
                count += 1;
            }
        }
    }
    if !on {
        saved.retain(|tid, _| Path::new(&format!("/proc/{tid}")).exists());
    }
    count
}

/// The open download or package lock of an app, if it has one.
pub fn busy_file(roots: &[i32], sids: &[i32]) -> Option<String> {
    for p in members(roots, sids) {
        let Ok(dir) = std::fs::read_dir(format!("/proc/{}/fd", p.pid)) else { continue };
        for fd in dir.flatten() {
            let Ok(target) = std::fs::read_link(fd.path()) else { continue };
            let target = target.to_string_lossy();
            if app_group::is_busy_file(&target) {
                return Some(target.into_owned());
            }
        }
    }
    None
}

/// What an app is made of, one per line: `program <file>` for each program
/// it runs, `pid <pid>` for each process, `pipewire` if it talks to
/// PipeWire directly.
pub fn describe(roots: &[i32], sids: &[i32]) -> String {
    let mut programs = Vec::new();
    let mut pids = Vec::new();
    let mut pipewire = false;
    for p in members(roots, sids) {
        pids.push(p.pid);
        let Ok(maps) = std::fs::File::open(format!("/proc/{}/maps", p.pid)) else { continue };
        let mut program = false;
        for line in BufReader::new(maps).split(b'\n').map_while(Result::ok) {
            let line = String::from_utf8_lossy(&line);
            pipewire |= line.contains("/libpipewire-");
            if program {
                continue;
            }
            if let Some(file) = app_group::program_of_maps_line(&line) {
                program = true;
                if !programs.iter().any(|f| f == file) {
                    programs.push(file.to_string());
                }
            }
        }
    }
    let mut out: Vec<String> = programs.iter().map(|f| format!("program {f}")).collect();
    out.extend(pids.iter().map(|pid| format!("pid {pid}")));
    if pipewire {
        out.push("pipewire".into());
    }
    out.join("\n")
}

/// Continue whatever an earlier TAWC left stopped. A job the user stopped in
/// a terminal has one, and stays as it is.
pub fn resume_leftovers() -> usize {
    app_group::snapshot()
        .iter()
        .filter(|p| p.state == b'T' && p.tty == 0)
        // SAFETY: no memory is passed.
        .filter(|p| unsafe { libc::kill(p.pid, libc::SIGCONT) == 0 })
        .count()
}

#[cfg(test)]
mod tests {
    use super::split_cores;

    #[test]
    fn splits_off_the_slowest_class() {
        let speeds: Vec<(u32, u64)> =
            [241, 241, 241, 241, 917, 917, 917, 1024].iter().enumerate().map(|(i, s)| (i as u32, *s)).collect();
        assert_eq!(split_cores(&speeds), Some((0x0f, 0xf0)));
    }

    #[test]
    fn one_class_is_no_split() {
        assert_eq!(split_cores(&[(0, 1024), (1, 1024)]), None);
        assert_eq!(split_cores(&[]), None);
    }
}
