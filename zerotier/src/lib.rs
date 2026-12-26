//! TAWC's embedded ZeroTier node. See
//! notes/zerotier.md for the design: the ZeroTierOne core runs on its own
//! thread ([`node`]), and [`bridge`] moves packets between Android's
//! tunnel and the joined networks.

mod batch;
pub mod bridge;
mod exits;
mod ffi;
pub mod node;
mod uplink;

pub use node::{tun_info, Config, Node, Snapshot};

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex, PoisonError};

    /// One node at a time: `dead_tunnel_is_left_alone` measures CPU time.
    static NODE: Mutex<()> = Mutex::new(());

    #[test]
    fn shim_layout() {
        assert_eq!(unsafe { ffi::tzt_netinfo_size() } as usize, std::mem::size_of::<ffi::TztNetinfo>());
    }

    #[test]
    fn node_creates_identity() {
        let _one = NODE.lock().unwrap_or_else(PoisonError::into_inner);
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(format!("target/test-state-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let mut node = Node::start(Config { state_dir: dir.clone(), on_change: Arc::new(|| {}) }).unwrap();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(20);
        while node.snapshot().address.is_empty() && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        let snap = node.snapshot();
        assert_eq!(snap.address.len(), 10, "{snap:?}");
        assert!(dir.join("identity.secret").exists());
        assert!(dir.join("port").exists());
        assert_eq!(node.sockets().len(), 2);
        node.stop();
        assert!(!node.snapshot().running);
        // Same identity on the next start.
        let again = Node::start(Config { state_dir: dir.clone(), on_change: Arc::new(|| {}) }).unwrap();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(20);
        while again.snapshot().address.is_empty() && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        assert_eq!(again.snapshot().address, snap.address);
        drop(again);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A tunnel Android has taken away reports an error at every poll, like
    /// a pipe without a writer; the node must not spin on it.
    #[test]
    fn dead_tunnel_is_left_alone() {
        use std::os::fd::{FromRawFd, OwnedFd};
        let _one = NODE.lock().unwrap_or_else(PoisonError::into_inner);
        let cpu_ms = || {
            let mut u: libc::rusage = unsafe { std::mem::zeroed() };
            unsafe { libc::getrusage(libc::RUSAGE_SELF, &mut u) };
            (u.ru_utime.tv_sec + u.ru_stime.tv_sec) * 1000 + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) as i64 / 1000
        };
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(format!("target/test-tun-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let node = Node::start(Config { state_dir: dir.clone(), on_change: Arc::new(|| {}) }).unwrap();
        let mut fds = [0; 2];
        assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
        let [tun, writer] = fds.map(|fd| unsafe { OwnedFd::from_raw_fd(fd) });
        drop(writer);
        node.set_tunnel(tun, vec![], vec![]);
        while node.snapshot().address.is_empty() {
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        std::thread::sleep(std::time::Duration::from_millis(500));
        let before = cpu_ms();
        std::thread::sleep(std::time::Duration::from_millis(1500));
        let used = cpu_ms() - before;
        drop(node);
        let _ = std::fs::remove_dir_all(&dir);
        assert!(used < 700, "{used} ms of CPU in 1500 ms");
    }

    /// Needs the internet: `cargo test -- --ignored comes_online`.
    #[test]
    #[ignore]
    fn comes_online() {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join(format!("target/test-online-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let node = Node::start(Config { state_dir: dir.clone(), on_change: Arc::new(|| {}) }).unwrap();
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(60);
        while !node.snapshot().online && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(200));
        }
        let online = node.snapshot().online;
        drop(node);
        let _ = std::fs::remove_dir_all(&dir);
        assert!(online, "no contact with ZeroTier's roots within 60 s");
    }
}
