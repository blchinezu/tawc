//! The driver: one thread owning the ZeroTier node, its UDP sockets, the
//! tunnel fd and the bridge. The app talks to it through [`Node`]
//! (commands over a channel, woken by an eventfd) and reads a JSON status
//! snapshot. Every core call and callback happens on this thread.
//!
//! State files live in the directory given at start:
//! `identity.public`, `identity.secret` (0600), `planet`, `port`,
//! `networks.d/<nwid>.conf`, `peers.d/<address>.peer`, `moons.d/<id>.moon`.

use std::collections::{HashMap, HashSet};
use std::ffi::{c_int, c_uint, c_void, CStr};
use std::fs;
use std::io::{self, Write};
use std::mem::{size_of, zeroed};
use std::net::{Ipv4Addr, Ipv6Addr};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use serde::Serialize;

use crate::batch::{Addr, Inbox, Outbox, RECV_MAX};
use crate::bridge::{Bridge, Header, NetState, OutFrame, Prefix4, Route4, ETH_IPV4};
use crate::exits::Exit;
use crate::ffi::{self, TztAddr, TztCallbacks, TztNetinfo};
use crate::uplink::{Families, Rescue};

const SOCK_V4: i64 = 1;
const SOCK_V6: i64 = 2;
const MTU_DEFAULT: u32 = 2800;
/// Packets taken from one socket or the tunnel before the others get their
/// turn, so that a call goes on beside a download.
const ROUND: usize = 64;
/// `_IOR('T', 210, unsigned int)`.
const TUNGETIFF: libc::c_ulong = 0x8004_54d2;

pub struct Config {
    pub state_dir: PathBuf,
    /// Called from the driver thread whenever the status snapshot changed.
    pub on_change: Arc<dyn Fn() + Send + Sync>,
}

enum Cmd {
    Join(u64),
    Leave(u64),
    /// The tunnel fd (owned from now on), the networks it carries and
    /// those of them routing all traffic; `None` detaches.
    Tunnel(Option<OwnedFd>, Vec<u64>, Vec<u64>),
    /// Closes the tunnel fd.
    Detach,
    /// The phone's traffic takes another network, or its address changed.
    NetworkChanged,
    Stop,
}

#[derive(Clone, Serialize, Default, Debug, PartialEq)]
pub struct RouteSnapshot {
    pub target: String,
    pub via: String,
}

#[derive(Clone, Serialize, Default, Debug, PartialEq)]
pub struct NetSnapshot {
    pub id: String,
    pub name: String,
    pub status: String,
    pub mac: String,
    pub mtu: u32,
    pub addresses: Vec<String>,
    pub routes: Vec<RouteSnapshot>,
    pub dns_domain: String,
    pub dns_servers: Vec<String>,
    /// Route-all networks: the exit node's address, and whether it
    /// answers (see `exits.rs`).
    pub exit: String,
    pub exit_ok: bool,
}

#[derive(Clone, Serialize, Default, Debug, PartialEq)]
pub struct Snapshot {
    pub running: bool,
    pub address: String,
    pub online: bool,
    pub port: u16,
    pub tunnel: bool,
    /// The tunnel interface, for tawcroot's policy (0 / empty: none).
    pub tun_index: u32,
    pub tun_name: String,
    pub networks: Vec<NetSnapshot>,
    /// The last self-test that came whole: its source address and when
    /// (epoch ms; 0 never).
    pub selftest_src: String,
    pub selftest_at: i64,
    pub error: String,
}

pub struct Node {
    tx: Sender<Cmd>,
    wake: OwnedFd,
    thread: Option<JoinHandle<()>>,
    snapshot: Arc<Mutex<Snapshot>>,
    sockets: Vec<RawFd>,
}

impl Node {
    /// Starts the driver: binds the UDP sockets and creates the node (a
    /// fresh identity on first use).
    pub fn start(cfg: Config) -> io::Result<Node> {
        fs::create_dir_all(&cfg.state_dir)?;
        let (udp4, udp6, port) = bind_sockets(&cfg.state_dir)?;
        let sockets = [udp4.as_ref(), udp6.as_ref()].iter().flatten().map(|f| f.as_raw_fd()).collect();
        let wake = eventfd()?;
        let wake_read = wake.try_clone()?;
        let (tx, rx) = channel();
        let snapshot = Arc::new(Mutex::new(Snapshot { running: true, port, ..Default::default() }));
        let snap = snapshot.clone();
        let (ready_tx, ready_rx) = channel();
        let thread = std::thread::Builder::new().name("zerotier".into()).spawn(move || {
            run(cfg, udp4, udp6, port, wake_read, rx, snap, ready_tx);
        })?;
        match ready_rx.recv() {
            Ok(Ok(())) => Ok(Node { tx, wake, thread: Some(thread), snapshot, sockets }),
            Ok(Err(e)) => {
                let _ = thread.join();
                Err(e)
            }
            Err(_) => {
                let _ = thread.join();
                Err(io::Error::other("zerotier thread died"))
            }
        }
    }

    fn send(&self, cmd: Cmd) {
        if self.tx.send(cmd).is_ok() {
            let one: u64 = 1;
            unsafe { libc::write(self.wake.as_raw_fd(), &one as *const u64 as *const c_void, 8) };
        }
    }

    pub fn join(&self, nwid: u64) {
        self.send(Cmd::Join(nwid));
    }

    pub fn leave(&self, nwid: u64) {
        self.send(Cmd::Leave(nwid));
    }

    /// Hands over the tunnel fd, the networks it carries and which of
    /// them route all traffic.
    pub fn set_tunnel(&self, fd: OwnedFd, nets: Vec<u64>, route_all: Vec<u64>) {
        self.send(Cmd::Tunnel(Some(fd), nets, route_all));
    }

    pub fn clear_tunnel(&self) {
        self.send(Cmd::Detach);
    }

    /// The phone's own traffic (not a VPN's) takes another network now, or
    /// has another address in it: the core starts over, see `renew`.
    pub fn network_changed(&self) {
        self.send(Cmd::NetworkChanged);
    }

    /// The UDP socket fds, for `VpnService.protect`.
    pub fn sockets(&self) -> &[RawFd] {
        &self.sockets
    }

    pub fn snapshot(&self) -> Snapshot {
        self.snapshot.lock().unwrap().clone()
    }

    pub fn status_json(&self) -> String {
        serde_json::to_string(&self.snapshot()).unwrap_or_default()
    }

    pub fn stop(&mut self) {
        if let Some(t) = self.thread.take() {
            self.send(Cmd::Stop);
            let _ = t.join();
        }
    }
}

impl Drop for Node {
    fn drop(&mut self) {
        self.stop();
    }
}

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

fn eventfd() -> io::Result<OwnedFd> {
    let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

fn random_port() -> u16 {
    let mut b = [0u8; 2];
    if let Ok(mut f) = fs::File::open("/dev/urandom") {
        let _ = io::Read::read_exact(&mut f, &mut b);
    }
    20000 + u16::from_le_bytes(b) % 40000
}

fn udp_socket(v6: bool, port: u16) -> io::Result<OwnedFd> {
    let family = if v6 { libc::AF_INET6 } else { libc::AF_INET };
    let fd = unsafe { libc::socket(family, libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    let one: c_int = 1;
    let buf: c_int = 1 << 20;
    unsafe {
        if v6 {
            libc::setsockopt(fd.as_raw_fd(), libc::IPPROTO_IPV6, libc::IPV6_V6ONLY, &one as *const _ as *const c_void, 4);
        }
        libc::setsockopt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_RCVBUF, &buf as *const _ as *const c_void, 4);
        libc::setsockopt(fd.as_raw_fd(), libc::SOL_SOCKET, libc::SO_SNDBUF, &buf as *const _ as *const c_void, 4);
    }
    let rc = if v6 {
        let mut sa: libc::sockaddr_in6 = unsafe { zeroed() };
        sa.sin6_family = libc::AF_INET6 as libc::sa_family_t;
        sa.sin6_port = port.to_be();
        unsafe { libc::bind(fd.as_raw_fd(), &sa as *const _ as *const libc::sockaddr, size_of::<libc::sockaddr_in6>() as u32) }
    } else {
        let mut sa: libc::sockaddr_in = unsafe { zeroed() };
        sa.sin_family = libc::AF_INET as libc::sa_family_t;
        sa.sin_port = port.to_be();
        unsafe { libc::bind(fd.as_raw_fd(), &sa as *const _ as *const libc::sockaddr, size_of::<libc::sockaddr_in>() as u32) }
    };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}

/// Binds IPv4 and IPv6 sockets on the saved port, picking (and saving) a
/// new random one if it's taken. The regular ZeroTier app owns 9993, so
/// TAWC never uses it. IPv6 is optional.
fn bind_sockets(dir: &Path) -> io::Result<(Option<OwnedFd>, Option<OwnedFd>, u16)> {
    let port_file = dir.join("port");
    let saved = fs::read_to_string(&port_file).ok().and_then(|s| s.trim().parse::<u16>().ok());
    let mut port = saved.unwrap_or_else(random_port);
    let mut last_err = None;
    for _ in 0..10 {
        match udp_socket(false, port) {
            Ok(v4) => {
                let v6 = udp_socket(true, port).ok();
                if saved != Some(port) {
                    let _ = write_atomic(&port_file, port.to_string().as_bytes(), false);
                }
                return Ok((Some(v4), v6, port));
            }
            Err(e) => {
                last_err = Some(e);
                port = random_port();
            }
        }
    }
    Err(last_err.unwrap_or_else(|| io::Error::other("no UDP port")))
}

fn write_atomic(path: &Path, data: &[u8], secret: bool) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("tmp");
    {
        let mut f = fs::File::create(&tmp)?;
        if secret {
            f.set_permissions(fs::Permissions::from_mode(0o600))?;
        }
        f.write_all(data)?;
        f.sync_all()?;
    }
    fs::rename(&tmp, path)
}

pub(crate) fn addr_to_string(a: &TztAddr, with_bits: bool) -> Option<String> {
    let ip = match a.family {
        4 => Ipv4Addr::new(a.ip[0], a.ip[1], a.ip[2], a.ip[3]).to_string(),
        6 => Ipv6Addr::from(a.ip).to_string(),
        _ => return None,
    };
    Some(if with_bits { format!("{ip}/{}", a.port) } else { ip })
}

fn v4(a: &TztAddr) -> Option<Ipv4Addr> {
    (a.family == 4).then(|| Ipv4Addr::new(a.ip[0], a.ip[1], a.ip[2], a.ip[3]))
}

fn sockaddr_from(a: &TztAddr) -> Addr {
    let mut ss: libc::sockaddr_storage = unsafe { zeroed() };
    if a.family == 4 {
        let sa = unsafe { &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in) };
        sa.sin_family = libc::AF_INET as libc::sa_family_t;
        sa.sin_port = a.port.to_be();
        sa.sin_addr.s_addr = u32::from_ne_bytes([a.ip[0], a.ip[1], a.ip[2], a.ip[3]]);
        (ss, size_of::<libc::sockaddr_in>() as u32)
    } else {
        let sa = unsafe { &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in6) };
        sa.sin6_family = libc::AF_INET6 as libc::sa_family_t;
        sa.sin6_port = a.port.to_be();
        sa.sin6_addr.s6_addr = a.ip;
        (ss, size_of::<libc::sockaddr_in6>() as u32)
    }
}

fn tzt_from(ss: &libc::sockaddr_storage) -> Option<TztAddr> {
    let mut a = TztAddr::default();
    match ss.ss_family as c_int {
        libc::AF_INET => {
            let sa = unsafe { &*(ss as *const _ as *const libc::sockaddr_in) };
            a.family = 4;
            a.port = u16::from_be(sa.sin_port);
            a.ip[..4].copy_from_slice(&sa.sin_addr.s_addr.to_ne_bytes());
        }
        libc::AF_INET6 => {
            let sa = unsafe { &*(ss as *const _ as *const libc::sockaddr_in6) };
            a.family = 6;
            a.port = u16::from_be(sa.sin6_port);
            a.ip = sa.sin6_addr.s6_addr;
        }
        _ => return None,
    }
    Some(a)
}

/// The phone's own addresses (not loopback, link-local, tunnels or
/// ZeroTier ranges), so peers on the same network can reach the node
/// directly.
fn local_addresses(port: u16, skip: impl Fn(&TztAddr) -> bool) -> Vec<TztAddr> {
    let mut out = Vec::new();
    let mut ifap: *mut libc::ifaddrs = std::ptr::null_mut();
    if unsafe { libc::getifaddrs(&mut ifap) } != 0 {
        return out;
    }
    let mut p = ifap;
    while !p.is_null() {
        let ifa = unsafe { &*p };
        p = ifa.ifa_next;
        let flags = ifa.ifa_flags as c_int;
        if ifa.ifa_addr.is_null() || flags & libc::IFF_UP == 0 || flags & libc::IFF_LOOPBACK != 0 {
            continue;
        }
        let name = unsafe { CStr::from_ptr(ifa.ifa_name) }.to_string_lossy();
        if name.starts_with("tun") || name.starts_with("zt") || name.starts_with("dummy") {
            continue;
        }
        let mut a = TztAddr { port, ..Default::default() };
        match unsafe { (*ifa.ifa_addr).sa_family } as c_int {
            libc::AF_INET => {
                let sa = unsafe { &*(ifa.ifa_addr as *const libc::sockaddr_in) };
                a.family = 4;
                a.ip[..4].copy_from_slice(&sa.sin_addr.s_addr.to_ne_bytes());
                if a.ip[0] == 169 && a.ip[1] == 254 {
                    continue;
                }
            }
            libc::AF_INET6 => {
                let sa = unsafe { &*(ifa.ifa_addr as *const libc::sockaddr_in6) };
                a.family = 6;
                a.ip = sa.sin6_addr.s6_addr;
                if a.ip[0] == 0xfe && a.ip[1] & 0xc0 == 0x80 {
                    continue;
                }
            }
            _ => continue,
        }
        if !skip(&a) && !out.contains(&a) {
            out.push(a);
        }
    }
    unsafe { libc::freeifaddrs(ifap) };
    out
}

/// Everything the core's callbacks touch. Lives in a Box whose address is
/// the callbacks' `ctx`; the loop never holds a reference to it across a
/// core call.
struct Ctx {
    dir: PathBuf,
    udp4: Option<OwnedFd>,
    udp6: Option<OwnedFd>,
    tun: Option<OwnedFd>,
    tun_name: String,
    tun_index: u32,
    bridge: Bridge,
    /// Frames to hand to the core once the current call returns.
    out: Vec<OutFrame>,
    /// Datagrams collected while the tunnel has more packets waiting.
    outbox: Outbox,
    /// Whether to collect them; else each leaves at once.
    collect: bool,
    /// Datagrams go out. While they fail none are collected: the core has
    /// to know.
    wire_ok: bool,
    families: Families,
    /// The core is being replaced: what the old one says doesn't count.
    renewing: bool,
    online: bool,
    nets: HashMap<u64, NetSnapshot>,
    /// Networks whose multicast subscriptions need refreshing.
    resubscribe: HashSet<u64>,
    dirty: bool,
}

impl Ctx {
    fn state_path(&self, kind: i32, id0: u64) -> Option<PathBuf> {
        use ffi::state::*;
        Some(match kind {
            IDENTITY_PUBLIC => self.dir.join("identity.public"),
            IDENTITY_SECRET => self.dir.join("identity.secret"),
            PLANET => self.dir.join("planet"),
            MOON => self.dir.join(format!("moons.d/{id0:016x}.moon")),
            PEER => self.dir.join(format!("peers.d/{id0:010x}.peer")),
            NETWORK_CONFIG => self.dir.join(format!("networks.d/{id0:016x}.conf")),
            _ => return None,
        })
    }

    /// True when `a` lies inside one of the joined networks: ZeroTier must
    /// never carry itself.
    fn inside_networks(&self, a: &TztAddr) -> bool {
        v4(a).is_some_and(|ip| self.bridge.covers(ip))
    }

    fn write_tun(&self, pkt: &[u8]) {
        if let Some(t) = &self.tun {
            unsafe { libc::write(t.as_raw_fd(), pkt.as_ptr() as *const c_void, pkt.len()) };
        }
    }

    /// Sends the collected datagrams.
    fn flush_wire(&mut self) {
        let (families, wire_ok) = (&mut self.families, &mut self.wire_ok);
        self.outbox.flush(|to, e| {
            if to.0.ss_family as c_int == libc::AF_INET {
                families.v4_failed(e);
            }
            *wire_ok &= full(e);
        });
    }
}

/// The socket's buffer is full: the datagram is dropped, as on any busy link.
fn full(e: &io::Error) -> bool {
    e.kind() == io::ErrorKind::WouldBlock
}

fn ctx<'a>(p: *mut c_void) -> &'a mut Ctx {
    unsafe { &mut *(p as *mut Ctx) }
}

extern "C" fn cb_state_get(c: *mut c_void, kind: c_int, id0: u64, _id1: u64, buf: *mut c_void, len: c_uint) -> c_int {
    let c = ctx(c);
    let Some(path) = c.state_path(kind, id0) else { return -1 };
    match fs::read(&path) {
        Ok(data) if data.len() <= len as usize => {
            unsafe { std::ptr::copy_nonoverlapping(data.as_ptr(), buf as *mut u8, data.len()) };
            data.len() as c_int
        }
        _ => -1,
    }
}

extern "C" fn cb_state_put(c: *mut c_void, kind: c_int, id0: u64, _id1: u64, data: *const c_void, len: c_int) {
    let c = ctx(c);
    let Some(path) = c.state_path(kind, id0) else { return };
    if len < 0 {
        let _ = fs::remove_file(&path);
        return;
    }
    let bytes = unsafe { std::slice::from_raw_parts(data as *const u8, len as usize) };
    if let Err(e) = write_atomic(&path, bytes, kind == ffi::state::IDENTITY_SECRET) {
        log::warn!("zerotier: saving {}: {e}", path.display());
    }
}

extern "C" fn cb_wire_send(c: *mut c_void, sock: i64, to: *const TztAddr, data: *const c_void, len: c_uint, ttl: c_uint) -> c_int {
    let c = ctx(c);
    let to = unsafe { &*to };
    let fd = match (to.family, sock) {
        (4, _) => c.udp4.as_ref(),
        (6, _) if c.families.v6() => c.udp6.as_ref(),
        _ => None,
    };
    let Some(fd) = fd else { return -1 };
    let addr = sockaddr_from(to);
    let fd = fd.as_raw_fd();
    if c.collect && ttl == 0 {
        let bytes = unsafe { std::slice::from_raw_parts(data as *const u8, len as usize) };
        if c.outbox.push(fd, &addr, bytes) {
            return 0;
        }
        c.flush_wire();
        if c.wire_ok && c.outbox.push(fd, &addr, bytes) {
            return 0;
        }
    }
    c.flush_wire();
    let set_ttl = ttl > 0 && to.family == 4;
    if set_ttl {
        let t: c_int = ttl as c_int;
        unsafe { libc::setsockopt(fd, libc::IPPROTO_IP, libc::IP_TTL, &t as *const _ as *const c_void, 4) };
    }
    let r = unsafe { libc::sendto(fd, data, len as usize, 0, &addr.0 as *const _ as *const libc::sockaddr, addr.1) };
    c.wire_ok = true;
    if r < 0 {
        let e = io::Error::last_os_error();
        if to.family == 4 {
            c.families.v4_failed(&e);
        }
        c.wire_ok = full(&e);
    }
    if set_ttl {
        let t: c_int = 64;
        unsafe { libc::setsockopt(fd, libc::IPPROTO_IP, libc::IP_TTL, &t as *const _ as *const c_void, 4) };
    }
    if r < 0 {
        -1
    } else {
        0
    }
}

extern "C" fn cb_frame(c: *mut c_void, nwid: u64, src: u64, _dst: u64, ethertype: c_uint, data: *const c_void, len: c_uint) {
    let c = ctx(c);
    let data = unsafe { std::slice::from_raw_parts(data as *const u8, len as usize) };
    if c.bridge.from_zerotier(nwid, src, ethertype as u16, data, now_ms(), &mut c.out) {
        c.write_tun(data);
    }
}

extern "C" fn cb_net_config(c: *mut c_void, nwid: u64, op: c_int, info: *const TztNetinfo) {
    let c = ctx(c);
    if c.renewing {
        return;
    }
    if op == ffi::op::DESTROY || op == ffi::op::DOWN || info.is_null() {
        c.nets.remove(&nwid);
        c.bridge.remove_net(nwid);
        c.dirty = true;
        return;
    }
    let info = unsafe { &*info };
    let (snap, state) = convert(info);
    // A renewed core without a saved configuration: the network goes on
    // with what is known until the controller answers.
    if snap.status == ffi::status_name(0) && c.nets.get(&nwid).is_some_and(|old| old.status == ffi::status_name(1)) {
        return;
    }
    c.nets.insert(nwid, snap);
    c.bridge.set_net(state);
    c.resubscribe.insert(nwid);
    c.dirty = true;
}

extern "C" fn cb_event(c: *mut c_void, event: c_int) {
    let c = ctx(c);
    if c.renewing {
        return;
    }
    match event {
        ffi::event::ONLINE => c.online = true,
        ffi::event::OFFLINE | ffi::event::DOWN => c.online = false,
        ffi::event::IDENTITY_COLLISION => log::error!("zerotier: identity collision"),
        _ => return,
    }
    c.dirty = true;
}

extern "C" fn cb_path_check(c: *mut c_void, addr: *const TztAddr) -> c_int {
    let c = ctx(c);
    let addr = unsafe { &*addr };
    if c.inside_networks(addr) || (addr.family == 6 && !c.families.v6()) {
        0
    } else {
        1
    }
}

fn convert(info: &TztNetinfo) -> (NetSnapshot, NetState) {
    let name = unsafe { CStr::from_ptr(info.name.as_ptr()) }.to_string_lossy().into_owned();
    let domain = unsafe { CStr::from_ptr(info.dns_domain.as_ptr()) }.to_string_lossy().into_owned();
    let addrs = &info.addrs[..(info.addr_count as usize).min(ffi::MAX_ADDRS)];
    let routes = &info.routes[..(info.route_count as usize).min(ffi::MAX_ROUTES)];
    let dns = &info.dns[..(info.dns_count as usize).min(ffi::MAX_DNS)];
    let mac = info.mac;
    let snap = NetSnapshot {
        id: format!("{:016x}", info.nwid),
        name,
        status: ffi::status_name(info.status).to_string(),
        mac: crate::bridge::mac_bytes(mac).iter().map(|b| format!("{b:02x}")).collect::<Vec<_>>().join(":"),
        mtu: if info.mtu == 0 { MTU_DEFAULT } else { info.mtu },
        addresses: addrs.iter().filter_map(|a| addr_to_string(a, true)).collect(),
        routes: routes
            .iter()
            .filter_map(|r| {
                Some(RouteSnapshot { target: addr_to_string(&r.target, true)?, via: addr_to_string(&r.via, false).unwrap_or_default() })
            })
            .collect(),
        dns_domain: domain,
        dns_servers: dns.iter().filter_map(|a| addr_to_string(a, false)).collect(),
        exit: String::new(),
        exit_ok: false,
    };
    let state = NetState {
        nwid: info.nwid,
        mac,
        addrs: addrs.iter().filter_map(|a| Some(Prefix4::new(v4(a)?, a.port as u8))).collect(),
        routes: routes
            .iter()
            .filter_map(|r| Some(Route4 { target: Prefix4::new(v4(&r.target)?, r.target.port as u8), via: v4(&r.via) }))
            .collect(),
    };
    (snap, state)
}

#[allow(clippy::too_many_arguments)]
fn run(
    cfg: Config,
    udp4: Option<OwnedFd>,
    udp6: Option<OwnedFd>,
    port: u16,
    wake: OwnedFd,
    rx: Receiver<Cmd>,
    snapshot: Arc<Mutex<Snapshot>>,
    ready: Sender<io::Result<()>>,
) {
    let cp: *mut Ctx = Box::into_raw(Box::new(Ctx {
        dir: cfg.state_dir.clone(),
        udp4,
        udp6,
        tun: None,
        tun_name: String::new(),
        tun_index: 0,
        bridge: Bridge::default(),
        out: Vec::new(),
        outbox: Outbox::new(),
        collect: false,
        wire_ok: false,
        families: Families::new(0),
        renewing: false,
        online: false,
        nets: HashMap::new(),
        resubscribe: HashSet::new(),
        dirty: true,
    }));
    let callbacks = Box::new(TztCallbacks {
        ctx: cp as *mut c_void,
        state_get: cb_state_get,
        state_put: cb_state_put,
        wire_send: cb_wire_send,
        frame: cb_frame,
        net_config: cb_net_config,
        event: cb_event,
        path_check: cb_path_check,
    });
    let mut rc: c_int = 0;
    let mut node = unsafe { ffi::tzt_node_new(&*callbacks, now_ms(), &mut rc) };
    if node.is_null() {
        drop(callbacks);
        drop(unsafe { Box::from_raw(cp) });
        let _ = ready.send(Err(io::Error::other(format!("ZeroTier node failed to start ({rc})"))));
        return;
    }
    let _ = ready.send(Ok(()));
    let address = format!("{:010x}", unsafe { ffi::tzt_address(node) });
    let aes = if unsafe { ffi::tzt_hardware_aes() } != 0 { "hardware" } else { "software" };
    log::info!("zerotier: node {address} on port {port}, {aes} AES");

    let mut next: i64 = 0;
    let mut joined: Vec<u64> = Vec::new();
    let mut rescue = Rescue::default();
    let mut subscribed: HashMap<u64, Vec<(u64, u32)>> = HashMap::new();
    let mut last_tick: i64 = 0;
    let mut exits: HashMap<u64, Exit> = HashMap::new();
    // Stands still while the phone sleeps (CLOCK_MONOTONIC).
    let started = Instant::now();
    let mut published_exits: Vec<(u64, String, bool)> = Vec::new();
    let mut published_selftest: Option<(Ipv4Addr, i64)> = None;
    let mut last_locals: i64 = i64::MIN / 2;
    let mut locals: Vec<TztAddr> = Vec::new();
    // Whether the IPv6 ones are among them.
    let mut local_v6 = false;
    let mut buf = vec![0u8; 65536];
    let mut inbox = Inbox::new();
    // Cleared when Android has taken the tunnel away: its fd then reports
    // an error for good, and polling it would spin.
    let mut tun_ok = true;

    'main: loop {
        let now = now_ms();
        let timeout = (next - now).clamp(0, 1000) as c_int;
        let (u4, u6, tun) = {
            let c = ctx(cp as *mut c_void);
            (
                c.udp4.as_ref().map(|f| f.as_raw_fd()).unwrap_or(-1),
                c.udp6.as_ref().map(|f| f.as_raw_fd()).unwrap_or(-1),
                c.tun.as_ref().filter(|_| tun_ok).map(|f| f.as_raw_fd()).unwrap_or(-1),
            )
        };
        let mut fds = [
            libc::pollfd { fd: wake.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: u4, events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: u6, events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: tun, events: libc::POLLIN, revents: 0 },
        ];
        unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, timeout) };

        let mut start_over = None;
        if fds[0].revents != 0 {
            let mut v: u64 = 0;
            unsafe { libc::read(wake.as_raw_fd(), &mut v as *mut u64 as *mut c_void, 8) };
            while let Ok(cmd) = rx.try_recv() {
                match cmd {
                    Cmd::Join(n) => {
                        join(node, n);
                        if !joined.contains(&n) {
                            joined.push(n);
                        }
                    }
                    Cmd::Leave(n) => {
                        joined.retain(|j| *j != n);
                        unsafe { ffi::tzt_leave(node, n) };
                        subscribed.remove(&n);
                    }
                    Cmd::Tunnel(fd, nets, route_all) => {
                        let c = ctx(cp as *mut c_void);
                        if let Some(f) = fd {
                            unsafe {
                                let fl = libc::fcntl(f.as_raw_fd(), libc::F_GETFL);
                                libc::fcntl(f.as_raw_fd(), libc::F_SETFL, fl | libc::O_NONBLOCK);
                            }
                            let (name, index) = tun_info(&f);
                            c.tun_name = name;
                            c.tun_index = index;
                            c.tun = Some(f);
                            tun_ok = true;
                        }
                        c.bridge.set_in_tunnel(nets);
                        c.bridge.set_route_all(route_all);
                        exits.retain(|n, _| c.bridge.exits().contains(n));
                        ask_exits(c, &mut exits, now_ms(), started.elapsed().as_millis() as i64, true);
                        c.dirty = true;
                    }
                    Cmd::Detach => {
                        let c = ctx(cp as *mut c_void);
                        c.tun = None;
                        c.tun_name.clear();
                        c.tun_index = 0;
                        c.bridge.set_in_tunnel([]);
                        c.bridge.set_route_all([]);
                        exits.clear();
                        c.dirty = true;
                    }
                    Cmd::NetworkChanged => {
                        let awake = started.elapsed().as_millis() as i64;
                        ctx(cp as *mut c_void).families = Families::new(awake);
                        rescue.restarted(silence(&exits, awake));
                        start_over = Some("another network");
                    }
                    Cmd::Stop => break 'main,
                }
            }
        }

        for (i, (fd, sock)) in [(u4, SOCK_V4), (u6, SOCK_V6)].into_iter().enumerate() {
            // Any event: an error without data (Android ends sockets when
            // the network changes) is cleared by reading it.
            if fds[i + 1].revents == 0 {
                continue;
            }
            for _ in 0..ROUND / RECV_MAX {
                let n = inbox.recv(fd);
                let now = now_ms();
                for d in 0..n {
                    let (from, data) = inbox.get(d);
                    let Some(from) = tzt_from(from).filter(|_| !data.is_empty()) else { continue };
                    if from.family == 4 {
                        ctx(cp as *mut c_void).families.heard_v4();
                    }
                    unsafe { ffi::tzt_process_wire(node, now, sock, &from, data.as_ptr() as *const c_void, data.len() as c_uint, &mut next) };
                }
                if n < RECV_MAX {
                    break;
                }
            }
        }

        // A command above may have replaced the tunnel since the poll; its
        // old fd is closed then.
        let same_tun = ctx(cp as *mut c_void).tun.as_ref().is_some_and(|f| f.as_raw_fd() == tun);
        if same_tun && fds[3].revents != 0 {
            // Those released by what just arrived are older.
            send_frames(node, cp, &mut next);
            for _ in 0..ROUND {
                let n = unsafe { libc::read(tun, buf.as_mut_ptr() as *mut c_void, buf.len()) };
                if n <= 0 {
                    let e = io::Error::last_os_error().kind();
                    if n == 0 || (e != io::ErrorKind::WouldBlock && e != io::ErrorKind::Interrupted) {
                        tun_ok = false;
                    }
                    break;
                }
                let pkt = &buf[..n as usize];
                let header = {
                    let c = ctx(cp as *mut c_void);
                    c.bridge.from_tunnel(pkt, now_ms(), &mut c.out)
                };
                if let Some(h) = header {
                    process_frame(node, h, ETH_IPV4, pkt, &mut next);
                }
                send_frames(node, cp, &mut next);
                // The first packet has left by itself, without waiting for
                // others. If more are there already, they go together.
                let c = ctx(cp as *mut c_void);
                c.collect = c.wire_ok;
            }
            let c = ctx(cp as *mut c_void);
            c.flush_wire();
            c.collect = false;
        }

        let now = now_ms();
        if now >= next {
            unsafe { ffi::tzt_process_background(node, now, &mut next) };
        }
        if now - last_tick >= 500 {
            last_tick = now;
            let c = ctx(cp as *mut c_void);
            let frames = c.bridge.tick(now);
            c.out.extend(frames);
            let awake = started.elapsed().as_millis() as i64;
            c.families.tick(awake);
            if c.families.v6() != local_v6 {
                local_v6 = c.families.v6();
                last_locals = i64::MIN / 2;
            }
            ask_exits(c, &mut exits, now, awake, false);
            if rescue.due(silence(&exits, awake)) {
                start_over = start_over.or(Some("no exit node answers"));
            }
            // Exit liveness and the self-test only reach the snapshot on change.
            let states = exit_states(c, &exits, awake);
            if states != published_exits {
                published_exits = states;
                c.dirty = true;
            }
            if c.bridge.selftest() != published_selftest {
                published_selftest = c.bridge.selftest();
                c.dirty = true;
            }
        }
        if let Some(why) = start_over {
            log::info!("zerotier: {why}, starting over");
            if renew(&mut node, &callbacks, cp, &joined) {
                next = 0;
                subscribed.clear();
                locals.clear();
                last_locals = i64::MIN / 2;
            }
            let c = ctx(cp as *mut c_void);
            ask_exits(c, &mut exits, now_ms(), started.elapsed().as_millis() as i64, true);
        }
        send_frames(node, cp, &mut next);

        if now - last_locals >= 60_000 {
            last_locals = now;
            let c = ctx(cp as *mut c_void);
            let found = local_addresses(port, |a| c.inside_networks(a) || (a.family == 6 && !c.families.v6()));
            if found != locals {
                unsafe { ffi::tzt_clear_local_addresses(node) };
                for a in &found {
                    unsafe { ffi::tzt_add_local_address(node, a) };
                }
                locals = found;
            }
        }

        let resub: Vec<u64> = ctx(cp as *mut c_void).resubscribe.drain().collect();
        for nwid in resub {
            let want = ctx(cp as *mut c_void).bridge.subscriptions(nwid);
            let have = subscribed.remove(&nwid).unwrap_or_default();
            for (mac, adi) in have.iter().filter(|g| !want.contains(g)) {
                unsafe { ffi::tzt_multicast_unsubscribe(node, nwid, *mac, *adi as libc::c_ulong) };
            }
            for (mac, adi) in want.iter().filter(|g| !have.contains(g)) {
                unsafe { ffi::tzt_multicast_subscribe(node, nwid, *mac, *adi as libc::c_ulong) };
            }
            subscribed.insert(nwid, want);
        }

        let c = ctx(cp as *mut c_void);
        if c.dirty {
            c.dirty = false;
            let mut nets: Vec<NetSnapshot> = c.nets.values().cloned().collect();
            for (nwid, exit, ok) in &published_exits {
                let id = format!("{nwid:016x}");
                if let Some(n) = nets.iter_mut().find(|n| n.id == id) {
                    n.exit = exit.clone();
                    n.exit_ok = *ok;
                }
            }
            nets.sort_by(|a, b| a.id.cmp(&b.id));
            let (selftest_src, selftest_at) = published_selftest.map(|(a, t)| (a.to_string(), t)).unwrap_or_default();
            let snap = Snapshot {
                running: true,
                address: address.clone(),
                online: c.online,
                port,
                tunnel: c.tun.is_some(),
                tun_index: c.tun_index,
                tun_name: c.tun_name.clone(),
                networks: nets,
                selftest_src,
                selftest_at,
                error: String::new(),
            };
            let changed = {
                let mut s = snapshot.lock().unwrap();
                let changed = *s != snap;
                *s = snap;
                changed
            };
            if changed {
                (cfg.on_change)();
            }
        }
    }

    unsafe { ffi::tzt_node_delete(node) };
    drop(callbacks);
    drop(unsafe { Box::from_raw(cp) });
    *snapshot.lock().unwrap() = Snapshot { running: false, port, address, ..Default::default() };
    (cfg.on_change)();
}

fn join(node: *mut c_void, nwid: u64) {
    unsafe { ffi::tzt_join(node, nwid) };
    // The core starts with the saved configuration and would ask for the
    // current one only 5 s from now. Until then other members may refuse
    // everything: the certificate in it is good for 30 minutes.
    unsafe { ffi::tzt_request_config(node, nwid) };
}

/// Starts the core over, as an app restart would: it forgets the old
/// network's paths and tells every root at once where the phone is now (by
/// itself it contacts them every 224 s, and members that use another root
/// than the phone can't reach it until then). The networks, the tunnel and
/// the learned MACs stay. False when a new core can't start: the old one
/// goes on.
fn renew(node: &mut *mut c_void, callbacks: &TztCallbacks, cp: *mut Ctx, joined: &[u64]) -> bool {
    let mut rc: c_int = 0;
    let new = unsafe { ffi::tzt_node_new(callbacks, now_ms(), &mut rc) };
    if new.is_null() {
        log::warn!("zerotier: the core didn't start over ({rc})");
        return false;
    }
    ctx(cp as *mut c_void).renewing = true;
    unsafe { ffi::tzt_node_delete(*node) };
    let c = ctx(cp as *mut c_void);
    c.renewing = false;
    c.online = false;
    c.dirty = true;
    *node = new;
    for &n in joined {
        join(new, n);
    }
    true
}

/// How long every exit node has owed an answer; 0 when one doesn't.
fn silence(exits: &HashMap<u64, Exit>, awake: i64) -> i64 {
    exits.values().map(|e| e.silence(awake)).min().unwrap_or(0)
}

/// Asks the exit nodes of the carried route-all networks for a sign of
/// life: those that are due, or all (`every`).
fn ask_exits(c: &mut Ctx, exits: &mut HashMap<u64, Exit>, now: i64, awake: i64, every: bool) {
    for nwid in c.bridge.exits() {
        let heard = c.bridge.exit_heard(nwid);
        let e = exits.entry(nwid).or_insert_with(|| Exit::new(heard));
        e.note(heard);
        if every || e.due(now) {
            if let Some(f) = c.bridge.probe_exit(nwid) {
                e.ask(now, awake);
                c.out.push(f);
            }
        }
    }
}

/// Per route-all network: its exit node and whether it answers.
fn exit_states(c: &Ctx, exits: &HashMap<u64, Exit>, awake: i64) -> Vec<(u64, String, bool)> {
    let mut v: Vec<(u64, String, bool)> = c
        .nets
        .keys()
        .filter_map(|&nwid| {
            let exit = c.bridge.exit_of(nwid)?;
            let ok = exits.get(&nwid).is_some_and(|e| e.ok(awake));
            Some((nwid, exit.to_string(), ok))
        })
        .collect();
    v.sort();
    v
}

/// The tunnel's interface name and index (TUNGETIFF), or empty and 0.
pub fn tun_info(fd: &OwnedFd) -> (String, u32) {
    let mut ifr = [0u8; 40];
    if unsafe { libc::ioctl(fd.as_raw_fd(), TUNGETIFF as _, ifr.as_mut_ptr()) } < 0 {
        return (String::new(), 0);
    }
    let end = ifr[..16].iter().position(|&b| b == 0).unwrap_or(16);
    let name = String::from_utf8_lossy(&ifr[..end]).into_owned();
    let index = unsafe { libc::if_nametoindex(ifr.as_ptr() as *const libc::c_char) };
    (name, index)
}

/// Hands queued frames to the core. Frames produced while doing so (ARP
/// answers from callbacks) are sent in the next round.
fn send_frames(node: *mut c_void, cp: *mut Ctx, next: &mut i64) {
    for _ in 0..8 {
        let frames = std::mem::take(&mut ctx(cp as *mut c_void).out);
        if frames.is_empty() {
            return;
        }
        for f in frames {
            process_frame(node, Header { nwid: f.nwid, src: f.src, dst: f.dst }, f.ethertype, &f.data, next);
        }
    }
}

fn process_frame(node: *mut c_void, h: Header, ethertype: u16, data: &[u8], next: &mut i64) {
    let (ptr, len) = (data.as_ptr() as *const c_void, data.len() as c_uint);
    unsafe { ffi::tzt_process_frame(node, now_ms(), h.nwid, h.src, h.dst, c_uint::from(ethertype), ptr, len, next) };
}
