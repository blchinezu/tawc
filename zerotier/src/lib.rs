//! TAWC's embedded ZeroTier node. See plans/zerotier.md (later
//! notes/zerotier.md) for the design: the ZeroTierOne core runs on its own
//! thread ([`node`]), and [`bridge`] moves packets between Android's
//! tunnel and the joined networks.

pub mod bridge;
mod ffi;
pub mod node;

pub use node::{tun_info, Config, Node, Snapshot};

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn shim_layout() {
        assert_eq!(unsafe { ffi::tzt_netinfo_size() } as usize, std::mem::size_of::<ffi::TztNetinfo>());
    }

    #[test]
    fn node_creates_identity() {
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
