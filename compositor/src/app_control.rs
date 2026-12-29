//! Pausing, slowing down and looking into a Linux app's processes, for
//! `battery/AppPower.kt`, which decides when (notes/battery.md). Guests run
//! under TAWC's own uid, so plain signals, priorities and core masks do it.

use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader};
use std::os::unix::fs::MetadataExt;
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
/// Browser pages stopped by themselves with [`hold`]: they stay so while
/// their app is paused and continued.
static HELD: Mutex<Option<HashSet<i32>>> = Mutex::new(None);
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

fn send(pid: i32, sig: i32) -> bool {
    // SAFETY: no memory is passed.
    unsafe { libc::kill(pid, sig) == 0 }
}

/// Of an app's processes, stop exactly those in `pids` on their own, and
/// continue those stopped so before. A window's process is never one: it
/// serves them all. Returns how many are stopped.
pub fn hold(roots: &[i32], sids: &[i32], pids: &[i32]) -> usize {
    let members: HashSet<i32> = members(roots, sids).iter().map(|p| p.pid).collect();
    let mut guard = locked(&HELD);
    let held = guard.as_mut().unwrap();
    held.retain(|pid| Path::new(&format!("/proc/{pid}")).exists());
    let wanted = to_hold(&members, roots, pids);
    let all_paused = is_paused(roots.first().copied().unwrap_or(0));
    for pid in members.iter().filter(|pid| !wanted.contains(pid)) {
        // Continued with the rest of the app, should that be paused.
        if held.remove(pid) && !all_paused {
            send(*pid, libc::SIGCONT);
        }
    }
    let count = wanted.len();
    for pid in wanted {
        if held.insert(pid) {
            send(pid, libc::SIGSTOP);
        }
    }
    count
}

fn to_hold(members: &HashSet<i32>, roots: &[i32], pids: &[i32]) -> HashSet<i32> {
    pids.iter().copied().filter(|pid| members.contains(pid) && !roots.contains(pid)).collect()
}

/// Let those of `pids` that are stopped by [`hold`] run for a moment, or end it.
pub fn breathe(pids: &[i32], run: bool) {
    let held = locked(&HELD);
    for pid in pids.iter().filter(|pid| held.as_ref().unwrap().contains(pid)) {
        send(*pid, if run { libc::SIGCONT } else { libc::SIGSTOP });
    }
}

/// Bytes in the hands of `pids`: their own memory and the shared memory they
/// have open. What a browser's stopped pages haven't read is there.
pub fn held_memory(pids: &[i32]) -> u64 {
    let mut seen = HashSet::new();
    let mut sum = own_memory_of(pids);
    for pid in pids {
        let Ok(fds) = std::fs::read_dir(format!("/proc/{pid}/fd")) else { continue };
        for fd in fds.flatten().map(|fd| fd.path()) {
            if !std::fs::read_link(&fd).is_ok_and(|target| is_shared_memory(&target.to_string_lossy())) {
                continue;
            }
            if let Ok(file) = std::fs::metadata(&fd) {
                if seen.insert((file.dev(), file.ino())) {
                    sum += file.blocks() * 512;
                }
            }
        }
    }
    sum
}

/// Much cheaper: the shared memory is everybody's, so only a change says something.
pub fn held_memory_roughly(pids: &[i32]) -> u64 {
    own_memory_of(pids) + shared_memory(&std::fs::read_to_string("/proc/meminfo").unwrap_or_default())
}

/// Of `/proc/meminfo`. It can be swapped out, so what is counts too.
fn shared_memory(meminfo: &str) -> u64 {
    let swapped = status_kb(meminfo, "SwapTotal:").saturating_sub(status_kb(meminfo, "SwapFree:"));
    (status_kb(meminfo, "Shmem:") + swapped) * 1024
}

fn own_memory_of(pids: &[i32]) -> u64 {
    pids.iter().map(|pid| own_memory(&std::fs::read_to_string(format!("/proc/{pid}/status")).unwrap_or_default())).sum()
}

fn status_kb(text: &str, name: &str) -> u64 {
    let value = text.lines().find_map(|line| line.strip_prefix(name)).unwrap_or_default();
    value.trim().trim_end_matches(" kB").parse().unwrap_or(0)
}

/// Of `/proc/<pid>/status`, swapped out or not.
fn own_memory(status: &str) -> u64 {
    (status_kb(status, "RssAnon:") + status_kb(status, "VmSwap:")) * 1024
}

fn is_shared_memory(fd_target: &str) -> bool {
    fd_target.starts_with("/memfd:") || fd_target.contains("/dev/shm/")
}

/// Whether one of `pids` has work to do. Takes 100 ms.
pub fn are_busy(pids: &[i32]) -> bool {
    let ticks = || -> Vec<u64> {
        let stat = |pid: &i32| std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap_or_default();
        pids.iter().map(|pid| cpu_ticks(&stat(pid))).collect()
    };
    let before = ticks();
    std::thread::sleep(std::time::Duration::from_millis(100));
    // 10 ms each: half of the time.
    ticks().iter().zip(before).any(|(now, before)| *now >= before + 5)
}

/// Of `/proc/<pid>/stat`: user and system time.
fn cpu_ticks(stat: &str) -> u64 {
    let after_name = stat.rfind(')').map_or("", |i| &stat[i + 1..]);
    after_name.split_whitespace().skip(11).take(2).filter_map(|n| n.parse::<u64>().ok()).sum()
}

/// Whether `pid`, which was told to stop, stands still or is gone. Takes a
/// moment, longer without a free core.
fn has_stopped(pid: i32) -> bool {
    let until = std::time::Instant::now() + std::time::Duration::from_millis(250);
    loop {
        let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).unwrap_or_default();
        if app_group::parse_stat(pid, &stat).is_none_or(|p| matches!(p.state, b'T' | b't' | b'Z' | b'X')) {
            return true;
        }
        if std::time::Instant::now() >= until {
            return false;
        }
        std::thread::sleep(std::time::Duration::from_micros(200));
    }
}

/// Returns how many processes got the signal.
pub fn signal(roots: &[i32], sids: &[i32], what: i32) -> usize {
    if what == PAUSE {
        let mut done = HashSet::new();
        // Until nothing new shows up: a process may fork before its turn.
        for _ in 0..4 {
            let before = done.len();
            let all = members(roots, sids);
            let inside: HashSet<i32> = all.iter().map(|p| p.pid).collect();
            let mut late = HashSet::new();
            for p in app_group::parents_first(all) {
                if done.contains(&p.pid) || app_group::is_stopped_job(&p) {
                    continue;
                }
                // A shell that isn't standing still yet when its program stops
                // takes the terminal back. Rather let that program run on.
                if p.tty != 0 && inside.contains(&p.ppid) && (late.contains(&p.ppid) || !has_stopped(p.ppid)) {
                    late.extend([p.ppid, p.pid]);
                    continue;
                }
                if send(p.pid, libc::SIGSTOP) {
                    done.insert(p.pid);
                }
            }
            if done.len() == before && late.is_empty() {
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
    let mut held = locked(&HELD);
    let held = held.as_mut().unwrap();
    if what == RESUME {
        stopped.retain(|pid| !held.contains(pid));
        let procs = app_group::snapshot().into_iter().filter(|p| stopped.contains(&p.pid)).collect();
        // To one that ended and whose pid is another of ours by now, it
        // means nothing.
        count = app_group::parents_first(procs).iter().rev().filter(|p| send(p.pid, libc::SIGCONT)).count();
    }
    for p in app_group::parents_first(members(roots, sids)).into_iter().rev() {
        let theirs = app_group::is_stopped_job(&p) || held.contains(&p.pid);
        if what == RESUME && (stopped.contains(&p.pid) || theirs) {
            continue;
        }
        held.remove(&p.pid);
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
    throttle_each(|| members(roots, sids).iter().map(|p| p.pid).collect(), on)
}

/// [`throttle`] for some processes of an app.
pub fn throttle_pids(roots: &[i32], sids: &[i32], pids: &[i32], on: bool) -> usize {
    throttle_each(|| members(roots, sids).iter().map(|p| p.pid).filter(|pid| pids.contains(pid)).collect(), on)
}

fn throttle_each(processes: impl Fn() -> Vec<i32>, on: bool) -> usize {
    let slow = cores().map(|(slow, _)| slow);
    let mut guard = locked(&NICE);
    let saved = guard.as_mut().unwrap();
    let mut count = 0;
    // Twice, as in [`boost_session`].
    for _ in 0..2 {
        count = 0;
        for tid in processes().into_iter().flat_map(threads) {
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

/// Those of `pids` whose sound stream runs, audible or not: Firefox plays
/// the sound of all pages in one thread, which waits for each of them.
pub fn with_sound(pids: &[i32]) -> Vec<i32> {
    let open: Vec<i32> = pids.iter().copied().filter(|pid| maps_contain(*pid, "/memfd:cubeb-shm")).collect();
    if open.is_empty() {
        return open;
    }
    // A stream keeps its memory while it is paused, but no thread wakes up for it.
    let before: Vec<u64> = open.iter().map(|pid| sound_wakeups(*pid)).collect();
    std::thread::sleep(std::time::Duration::from_millis(250));
    open.into_iter().zip(before).filter(|(pid, n)| sound_wakeups(*pid) > n + 1).map(|(pid, _)| pid).collect()
}

fn maps_contain(pid: i32, what: &str) -> bool {
    let Ok(maps) = std::fs::File::open(format!("/proc/{pid}/maps")) else { return false };
    BufReader::new(maps).split(b'\n').map_while(Result::ok).any(|l| String::from_utf8_lossy(&l).contains(what))
}

/// How often the threads of Firefox's sound client had something to do.
fn sound_wakeups(pid: i32) -> u64 {
    threads(pid)
        .iter()
        .map(|tid| format!("/proc/{pid}/task/{tid}"))
        .filter(|t| std::fs::read_to_string(format!("{t}/comm")).is_ok_and(|name| name.starts_with("AudioIP")))
        .filter_map(|t| voluntary_switches(&std::fs::read_to_string(format!("{t}/status")).ok()?))
        .sum()
}

fn voluntary_switches(status: &str) -> Option<u64> {
    status.lines().find_map(|l| l.strip_prefix("voluntary_ctxt_switches:"))?.trim().parse().ok()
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

/// The line settings of the terminal behind the pty master `fd`: 1 for
/// waiting for whole lines (`ICANON`), 2 for showing what is typed (`ECHO`).
/// -1 when it is gone.
pub fn tty_mode(fd: i32) -> i32 {
    let mut settings = std::mem::MaybeUninit::<libc::termios>::zeroed();
    // SAFETY: the kernel fills a live termios.
    if unsafe { libc::tcgetattr(fd, settings.as_mut_ptr()) } != 0 {
        return -1;
    }
    // SAFETY: filled by the successful call; zeroed before.
    let flags = unsafe { settings.assume_init() }.c_lflag;
    (flags & libc::ICANON != 0) as i32 | ((flags & libc::ECHO != 0) as i32) << 1
}

#[cfg(test)]
mod tests {
    use super::{cpu_ticks, is_shared_memory, own_memory, shared_memory, split_cores, to_hold, voluntary_switches};
    use std::collections::HashSet;

    /// Throttled in the background, a terminal stops and goes on every few seconds.
    #[test]
    fn a_shell_keeps_its_program_in_front() {
        use std::os::fd::FromRawFd;
        use std::os::unix::process::CommandExt;
        use std::time::Duration;
        let (mut master, mut slave) = (0, 0);
        let none = std::ptr::null_mut::<libc::termios>();
        // SAFETY: fills the two descriptors.
        assert_eq!(unsafe { libc::openpty(&mut master, &mut slave, std::ptr::null_mut(), none, std::ptr::null_mut()) }, 0);
        // SAFETY: a descriptor of its own for each.
        let tty = || unsafe { std::process::Stdio::from_raw_fd(libc::dup(slave)) };
        let mut bash = std::process::Command::new("bash");
        bash.args(["--norc", "-i"]).stdin(tty()).stdout(tty()).stderr(tty());
        // SAFETY: only system calls between fork and exec.
        unsafe {
            bash.pre_exec(|| {
                libc::setsid();
                libc::ioctl(0, libc::TIOCSCTTY, 0);
                Ok(())
            })
        };
        let mut bash = bash.spawn().unwrap();
        let shell = bash.id() as i32;
        let typed = b"sleep 4321\n";
        // SAFETY: of that length.
        assert_eq!(unsafe { libc::write(master, typed.as_ptr().cast(), typed.len()) }, typed.len() as isize);
        // SAFETY: no memory is passed.
        let in_front = || unsafe { libc::tcgetpgrp(master) };
        let program = (0..500)
            .find_map(|_| {
                std::thread::sleep(Duration::from_millis(10));
                Some(in_front()).filter(|p| *p > 0 && *p != shell)
            })
            .expect("bash runs what is typed");
        for _ in 0..300 {
            assert_eq!(super::signal(&[shell], &[], super::PAUSE), 2);
            super::signal(&[shell], &[], super::RESUME);
            std::thread::sleep(Duration::from_millis(3));
        }
        std::thread::sleep(Duration::from_millis(200));
        let after = in_front();
        super::signal(&[shell], &[], super::KILL);
        bash.wait().unwrap();
        // SAFETY: both are this test's.
        unsafe { (libc::close(master), libc::close(slave)) };
        assert_eq!(after, program, "bash took its terminal back");
    }

    #[test]
    fn holds_only_the_apps_own_processes_and_no_window() {
        let members = HashSet::from([10, 11, 12, 13]);
        assert_eq!(to_hold(&members, &[10], &[10, 11, 13, 99]), HashSet::from([11, 13]));
    }

    #[test]
    fn reads_memory_and_time_of_a_process() {
        let status = "Name:\tzen\nVmRSS:\t  900 kB\nRssAnon:\t  300 kB\nRssFile:\t  600 kB\nVmSwap:\t  20 kB\n";
        assert_eq!(own_memory(status), 320 * 1024);
        assert_eq!(own_memory(""), 0);
        let meminfo = "MemFree: 1 kB\nSwapTotal:  500 kB\nSwapFree:  460 kB\nShmem:  100 kB\nShmemHugePages: 7 kB\n";
        assert_eq!(shared_memory(meminfo), 140 * 1024);
        assert_eq!(cpu_ticks("77 (Web Co (x) S 1 1 1 0 -1 4194560 9 0 0 0 250 30 5 5 20 0 29 0"), 280);
        assert_eq!(cpu_ticks(""), 0);
        assert!(is_shared_memory("/memfd:mozilla-ipc (deleted)"));
        assert!(!is_shared_memory("socket:[123]"));
    }

    #[test]
    fn reads_how_often_a_thread_slept() {
        let status = "Name:\tAudioIP\nvoluntary_ctxt_switches:\t34\nnonvoluntary_ctxt_switches:\t7\n";
        assert_eq!(voluntary_switches(status), Some(34));
        assert_eq!(voluntary_switches("Name:\tx\n"), None);
    }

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
