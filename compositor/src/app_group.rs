//! Which processes make up a Linux app, for pausing and slowing it down
//! (app_control.rs, notes/battery.md). Std only, so it can be unit tested on
//! the host: `rustc --edition 2021 --test compositor/src/app_group.rs`.
//!
//! An app is the session its launch started plus everything descending from
//! its windows' processes. Programs the session bus started share the bus's
//! session, so for those only the window's process tree counts.

use std::collections::HashSet;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Proc {
    pub pid: i32,
    pub ppid: i32,
    pub sid: i32,
    /// Controlling terminal, 0 for none.
    pub tty: i32,
    /// `R`, `S`, `T` (stopped), ...
    pub state: u8,
}

/// `/proc/<pid>/stat`: the name may hold spaces and parens.
pub fn parse_stat(pid: i32, stat: &str) -> Option<Proc> {
    let mut rest = stat[stat.rfind(')')? + 1..].split_whitespace();
    let state = *rest.next()?.as_bytes().first()?;
    let ppid = rest.next()?.parse().ok()?;
    let sid = rest.nth(1)?.parse().ok()?;
    let tty = rest.next()?.parse().ok()?;
    Some(Proc { pid, ppid, sid, tty, state })
}

/// Every process this app may see, without itself.
pub fn snapshot() -> Vec<Proc> {
    let own = std::process::id() as i32;
    let Ok(dir) = std::fs::read_dir("/proc") else { return Vec::new() };
    dir.flatten()
        .filter_map(|e| e.file_name().to_str()?.parse::<i32>().ok())
        .filter(|pid| *pid != own)
        .filter_map(|pid| parse_stat(pid, &std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?))
        .collect()
}

/// The processes of sessions `sids`, `roots`, and all their descendants.
pub fn members(procs: &[Proc], roots: &[i32], sids: &[i32]) -> Vec<Proc> {
    let mut set: HashSet<i32> = procs
        .iter()
        .filter(|p| roots.contains(&p.pid) || sids.contains(&p.sid))
        .map(|p| p.pid)
        .collect();
    loop {
        let before = set.len();
        for p in procs {
            if set.contains(&p.ppid) {
                set.insert(p.pid);
            }
        }
        if set.len() == before {
            break;
        }
    }
    procs.iter().filter(|p| set.contains(&p.pid)).copied().collect()
}

/// How many of `procs` a process descends from.
fn depth(procs: &[Proc], pid: i32) -> usize {
    let mut depth = 0;
    let mut at = pid;
    while let Some(p) = procs.iter().find(|p| p.pid == at) {
        // Pids that changed hands during the snapshot could make a circle.
        if depth > procs.len() {
            break;
        }
        depth += 1;
        at = p.ppid;
    }
    depth
}

/// `procs` with every process before its children: the order to stop them in,
/// and backwards the one to continue them in. A shell that sees its program
/// stop takes the terminal back and calls it a stopped job.
pub fn parents_first(procs: Vec<Proc>) -> Vec<Proc> {
    let mut sorted: Vec<(usize, Proc)> = procs.iter().map(|p| (depth(&procs, p.pid), *p)).collect();
    sorted.sort_by_key(|(depth, _)| *depth);
    sorted.into_iter().map(|(_, p)| p).collect()
}

/// A job the user stopped in a terminal (Ctrl+Z): theirs to continue.
pub fn is_stopped_job(p: &Proc) -> bool {
    p.state == b'T' && p.tty != 0
}

#[derive(Debug, PartialEq, Eq)]
pub struct Group {
    /// Pids of the windows' processes.
    pub roots: Vec<i32>,
    /// Sessions that belong to the app as a whole.
    pub sids: Vec<i32>,
    /// One of its processes has a terminal: a terminal program, or
    /// something started from one.
    pub tty: bool,
}

/// Sort windows (by their process) into apps. `services` are the session
/// leaders of TAWC's helpers and `own_sid` is TAWC's: sessions that never
/// belong to one app. Windows whose process trees overlap are one app.
pub fn groups(procs: &[Proc], windows: &[i32], services: &[i32], own_sid: i32) -> Vec<Group> {
    let mut out: Vec<(Group, HashSet<i32>)> = Vec::new();
    for &window in windows {
        let Some(root) = procs.iter().find(|p| p.pid == window) else { continue };
        let shared = root.sid == 0 || root.sid == own_sid || services.contains(&root.sid);
        let sids = if shared { Vec::new() } else { vec![root.sid] };
        let tree = members(procs, &[window], &sids);
        let mut group = Group { roots: vec![window], sids, tty: tree.iter().any(|p| p.tty != 0) };
        let mut pids: HashSet<i32> = tree.iter().map(|p| p.pid).collect();
        let mut i = 0;
        while i < out.len() {
            if out[i].1.is_disjoint(&pids) {
                i += 1;
                continue;
            }
            let (other, other_pids) = out.remove(i);
            group.roots.extend(other.roots);
            group.sids.extend(other.sids);
            group.tty |= other.tty;
            pids.extend(other_pids);
        }
        group.roots.sort_unstable();
        group.roots.dedup();
        group.sids.sort_unstable();
        group.sids.dedup();
        out.push((group, pids));
    }
    out.into_iter().map(|(g, _)| g).collect()
}

/// An open file that says the app is in the middle of something: a download
/// or a package install.
pub fn is_busy_file(path: &str) -> bool {
    let name = path.rsplit('/').next().unwrap_or(path);
    if [".part", ".crdownload", ".opdownload"].iter().any(|end| name.ends_with(end)) {
        return true;
    }
    [
        "/var/lib/dpkg/lock",
        "/var/lib/dpkg/lock-frontend",
        "/var/cache/apt/archives/lock",
        "/var/lib/apt/lists/lock",
        "/var/lib/pacman/db.lck",
    ]
    .iter()
    .any(|end| path.ends_with(end))
}

/// Tools half the system runs: opening one says nothing about an app.
const COMMON: [&str; 9] = ["sh", "dash", "bash", "zsh", "busybox", "env", "cat", "sleep", "tee"];

/// The guest program in a line of `/proc/<pid>/maps`, if the line maps one's
/// code (and not a library's, or tawcroot's own).
pub fn program_of_maps_line(line: &str) -> Option<&str> {
    let mut fields = line.splitn(6, ' ');
    let perms = fields.nth(1)?;
    if !perms.contains('x') {
        return None;
    }
    let path = line[line.find('/')?..].trim_end();
    let path = path.strip_suffix(" (deleted)").unwrap_or(path);
    if !path.contains("/rootfs/") {
        return None;
    }
    let name = path.rsplit('/').next()?;
    let library = name.contains(".so") || name.starts_with("ld-");
    (!library && !COMMON.contains(&name)).then_some(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(pid: i32, ppid: i32, sid: i32, tty: i32) -> Proc {
        Proc { pid, ppid, sid, tty, state: b'S' }
    }

    const OWN: i32 = 9;

    #[test]
    fn stat_with_parens_in_the_name() {
        let got = parse_stat(42, "42 (Web (a) b) T 7 42 40 34816 42 4194560 1 2 3");
        assert_eq!(got, Some(Proc { pid: 42, ppid: 7, sid: 40, tty: 34816, state: b'T' }));
        assert_eq!(parse_stat(42, "42 (short) S 7"), None);
    }

    #[test]
    fn a_launch_is_its_session_and_descendants() {
        let procs = [p(100, 1, 100, 0), p(101, 100, 100, 0), p(102, 101, 102, 0), p(103, 102, 102, 0), p(200, 1, 200, 0)];
        let got = groups(&procs, &[101], &[], OWN);
        assert_eq!(got, vec![Group { roots: vec![101], sids: vec![100], tty: false }]);
        let pids: Vec<i32> = members(&procs, &[101], &[100]).iter().map(|p| p.pid).collect();
        assert_eq!(pids, vec![100, 101, 102, 103]);
    }

    #[test]
    fn bus_started_programs_dont_take_the_bus_along() {
        // 41 is the session bus, 80 Files, 81 its child, 70 gvfsd.
        let procs = [p(41, 9, 41, 0), p(70, 1, 41, 0), p(80, 1, 41, 0), p(81, 80, 41, 0)];
        let got = groups(&procs, &[80], &[41], OWN);
        assert_eq!(got, vec![Group { roots: vec![80], sids: vec![], tty: false }]);
        let pids: Vec<i32> = members(&procs, &[80], &[]).iter().map(|p| p.pid).collect();
        assert_eq!(pids, vec![80, 81]);
    }

    #[test]
    fn tawcs_own_session_is_never_an_app() {
        let procs = [p(50, 9, OWN, 0), p(51, 9, OWN, 0)];
        assert_eq!(groups(&procs, &[50], &[], OWN), vec![Group { roots: vec![50], sids: vec![], tty: false }]);
    }

    #[test]
    fn overlapping_windows_are_one_app() {
        // Files (100) opened LibreOffice, which made its own session (110).
        let procs = [p(100, 1, 100, 0), p(110, 100, 110, 0), p(200, 1, 200, 0)];
        let got = groups(&procs, &[110, 200, 100], &[], OWN);
        assert_eq!(
            got,
            vec![
                Group { roots: vec![200], sids: vec![200], tty: false },
                Group { roots: vec![100, 110], sids: vec![100, 110], tty: false },
            ]
        );
    }

    #[test]
    fn two_windows_of_one_process() {
        let procs = [p(100, 1, 100, 0)];
        assert_eq!(groups(&procs, &[100, 100], &[], OWN), vec![Group { roots: vec![100], sids: vec![100], tty: false }]);
    }

    #[test]
    fn a_terminal_program_is_known_by_its_shell() {
        let procs = [p(100, 1, 100, 0), p(101, 100, 101, 34817)];
        assert!(groups(&procs, &[100], &[], OWN)[0].tty);
    }

    #[test]
    fn shells_come_before_what_they_run() {
        // A shell (50) with an editor (20) that runs a formatter (90), listed in any order.
        let procs = vec![p(90, 20, 50, 1), p(20, 50, 50, 1), p(50, 9, 50, 1), p(21, 50, 50, 1)];
        let pids: Vec<i32> = parents_first(procs).iter().map(|p| p.pid).collect();
        assert_eq!(pids, vec![50, 20, 21, 90]);
        // Never ends, whatever /proc said.
        assert_eq!(parents_first(vec![p(1, 2, 1, 0), p(2, 1, 1, 0)]).len(), 2);
    }

    #[test]
    fn a_stopped_job_has_a_terminal() {
        let stopped = |tty| Proc { state: b'T', ..p(5, 4, 4, tty) };
        assert!(is_stopped_job(&stopped(34817)));
        assert!(!is_stopped_job(&stopped(0)));
        assert!(!is_stopped_job(&p(5, 4, 4, 34817)));
    }

    #[test]
    fn a_window_whose_process_is_gone_has_no_app() {
        assert_eq!(groups(&[p(100, 1, 100, 0)], &[300], &[], OWN), vec![]);
    }

    #[test]
    fn busy_files() {
        for path in [
            "/data/x/rootfs/root/Downloads/abc.iso.part",
            "/data/x/rootfs/root/Downloads/Unconfirmed 1.crdownload",
            "/data/x/rootfs/var/lib/dpkg/lock-frontend",
            "/data/x/rootfs/var/lib/pacman/db.lck",
        ] {
            assert!(is_busy_file(path), "{path}");
        }
        for path in ["/data/x/rootfs/root/parts", "socket:[123]", "/data/x/rootfs/root/.lock"] {
            assert!(!is_busy_file(path), "{path}");
        }
    }

    #[test]
    fn program_files() {
        let map = |path: &str, perms: &str| format!("7000-8000 {perms} 00000000 fd:01 123                        {path}\n");
        let zen = map("/data/data/a/distros/t/rootfs/opt/zen/zen", "r-xp");
        assert_eq!(program_of_maps_line(&zen), Some("/data/data/a/distros/t/rootfs/opt/zen/zen"));
        let gone = map("/data/data/a/distros/t/rootfs/usr/bin/my app (deleted)", "r-xp");
        assert_eq!(program_of_maps_line(&gone), Some("/data/data/a/distros/t/rootfs/usr/bin/my app"));
        for line in [
            map("/data/data/a/distros/t/rootfs/opt/zen/zen", "r--p"),
            map("/data/data/a/distros/t/rootfs/usr/lib/libc.so.6", "r-xp"),
            map("/data/data/a/distros/t/rootfs/usr/lib/ld-linux-aarch64.so.1", "r-xp"),
            map("/data/data/a/distros/t/rootfs/usr/bin/bash", "r-xp"),
            map("/data/app/x/lib/arm64/libtawcroot.so", "r-xp"),
            "7000-8000 r-xp 00000000 00:00 0\n".to_string(),
        ] {
            assert_eq!(program_of_maps_line(&line), None, "{line}");
        }
    }
}
