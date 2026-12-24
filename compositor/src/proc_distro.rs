//! Which distro a process belongs to, from its `/proc` paths. Std only, so
//! it can be unit tested on the host:
//! `rustc --edition 2021 --test compositor/src/proc_distro.rs`.
//! `tasks/AppUidProcfsScanner.kt` answers the same for the task manager.

use std::io::{BufRead, BufReader};

/// Id of the install `pid` runs in, or None (unknown, not a guest, or a
/// `chroot` guest, whose `/proc` files the app can't read).
pub fn distro_of_pid(distros_dir: &str, pid: i32) -> Option<String> {
    let roots = spellings(distros_dir);
    // Cheap, and right unless the program moved to a directory outside.
    for link in ["cwd", "exe", "root"] {
        if let Ok(target) = std::fs::read_link(format!("/proc/{pid}/{link}")) {
            if let Some(id) = distro_of_path(&roots, &target.to_string_lossy()) {
                return Some(id.to_string());
            }
        }
    }
    // tawcroot's own binary is `exe`; the guest's are mapped files.
    let maps = std::fs::File::open(format!("/proc/{pid}/maps")).ok()?;
    for line in BufReader::new(maps).split(b'\n') {
        let line = line.ok()?;
        let line = String::from_utf8_lossy(&line);
        if let Some(id) = line.find('/').and_then(|at| distro_of_path(&roots, &line[at..])) {
            return Some(id.to_string());
        }
    }
    None
}

/// The app's data dir has two names; `/proc` shows the one the path was
/// opened through.
fn spellings(distros_dir: &str) -> Vec<String> {
    let dir = distros_dir.trim_end_matches('/');
    let mut out = vec![dir.to_string()];
    for (a, b) in [("/data/data/", "/data/user/0/"), ("/data/user/0/", "/data/data/")] {
        if let Some(rest) = dir.strip_prefix(a) {
            out.push(format!("{b}{rest}"));
        }
    }
    out
}

/// `<id>` of `<distros>/<id>/rootfs[/...]`.
fn distro_of_path<'a>(roots: &[String], path: &'a str) -> Option<&'a str> {
    let rest = roots.iter().find_map(|r| path.strip_prefix(r.as_str())?.strip_prefix('/'))?;
    let (id, rest) = rest.split_once('/')?;
    // An unlinked directory reads as "rootfs (deleted)".
    let in_rootfs = rest == "rootfs" || rest.starts_with("rootfs/") || rest.starts_with("rootfs ");
    (in_rootfs && !id.is_empty()).then_some(id)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DIR: &str = "/data/user/0/me.phie.tawc/distros";

    #[test]
    fn rootfs_paths() {
        let roots = spellings(DIR);
        let of = |p| distro_of_path(&roots, p);
        assert_eq!(of("/data/user/0/me.phie.tawc/distros/arch/rootfs"), Some("arch"));
        assert_eq!(of("/data/data/me.phie.tawc/distros/arch/rootfs/usr/lib/x.so"), Some("arch"));
        assert_eq!(of("/data/data/me.phie.tawc/distros/deb-2/rootfs (deleted)"), Some("deb-2"));
    }

    #[test]
    fn other_paths() {
        let roots = spellings(DIR);
        let of = |p| distro_of_path(&roots, p);
        assert_eq!(of("/data/data/me.phie.tawc/distros/arch/launcher/x"), None);
        assert_eq!(of("/data/data/me.phie.tawc/distros/arch/rootfs-old/x"), None);
        assert_eq!(of("/data/data/me.phie.tawc/distros"), None);
        assert_eq!(of("/data/data/me.phie.tawc.dev/distros/arch/rootfs"), None);
        assert_eq!(of("/storage/emulated/0/distros/arch/rootfs"), None);
        assert_eq!(of("/data/data/me.phie.tawc/distrosx/arch/rootfs"), None);
    }

    /// This process has a cwd and mapped files outside any distro.
    #[test]
    fn not_a_guest() {
        assert_eq!(distro_of_pid(DIR, std::process::id() as i32), None);
        assert_eq!(distro_of_pid(DIR, -1), None);
    }

    /// `spawn` returns before the child's files are mapped.
    fn started(distros: &str, pid: u32) -> Option<String> {
        (0..200).find_map(|_| {
            distro_of_pid(distros, pid as i32).or_else(|| {
                std::thread::sleep(std::time::Duration::from_millis(10));
                None
            })
        })
    }

    /// A process whose only trace of the distro is a mapped file or its cwd.
    #[test]
    fn real_process() {
        let dir = std::env::temp_dir().join(format!("proc-distro-{}", std::process::id()));
        let root = dir.join("distros/deb/rootfs");
        std::fs::create_dir_all(&root).unwrap();
        let distros = dir.join("distros");
        let distros = distros.to_str().unwrap();
        let mut child = std::process::Command::new("sleep").arg("30").current_dir(&root).spawn().unwrap();
        assert_eq!(started(distros, child.id()).as_deref(), Some("deb"));
        child.kill().unwrap();
        child.wait().unwrap();
        std::fs::copy("/bin/sleep", root.join("sleep")).unwrap();
        let mut child = std::process::Command::new(root.join("sleep")).arg("30").current_dir("/").spawn().unwrap();
        assert_eq!(started(distros, child.id()).as_deref(), Some("deb"));
        child.kill().unwrap();
        child.wait().unwrap();
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
