//! Between Android's tunnel and ZeroTier's virtual Ethernet. The tunnel
//! carries bare IP packets; each ZeroTier network is an Ethernet segment
//! where TAWC has its own MAC and addresses. Outgoing packets are framed
//! for the network they belong to (by source address, else by route) and
//! sent to the next hop's MAC, learned with ARP. Incoming frames addressed
//! to TAWC go to the tunnel; ARP requests for its addresses are answered.
//!
//! IPv4 only for now: IPv6 packets are dropped both ways.
//!
//! "Route all traffic" networks also forward everything else to their
//! exit node (the gateway of their default route), but only packets
//! from one of TAWC's addresses in that network. Other networks ignore
//! a default route Central may push. The exit node is probed with ARP
//! and every frame from it counts as a sign of life.
//!
//! Pure logic: no sockets, no clock. The driver passes `now` (ms) in and
//! sends the frames added to `out`. A packet that needs no waiting is not
//! copied: the bridge only says where it goes.

use std::collections::{HashMap, HashSet};
use std::net::Ipv4Addr;

pub const ETH_IPV4: u16 = 0x0800;
pub const ETH_ARP: u16 = 0x0806;
pub const BROADCAST_MAC: u64 = 0xffff_ffff_ffff;

/// A learned MAC is trusted this long.
const ARP_TTL_MS: i64 = 300_000;
/// Packets wait this long for an ARP answer, then are dropped.
const PENDING_TTL_MS: i64 = 5_000;
/// ARP requests for one address are resent at most this often.
const ARP_RETRY_MS: i64 = 1_000;
const PENDING_MAX: usize = 32;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Prefix4 {
    pub addr: Ipv4Addr,
    pub bits: u8,
}

impl Prefix4 {
    pub fn new(addr: Ipv4Addr, bits: u8) -> Self {
        Prefix4 { addr, bits: bits.min(32) }
    }

    fn mask(&self) -> u32 {
        if self.bits == 0 {
            0
        } else {
            u32::MAX << (32 - u32::from(self.bits))
        }
    }

    pub fn contains(&self, ip: Ipv4Addr) -> bool {
        let m = self.mask();
        u32::from(self.addr) & m == u32::from(ip) & m
    }

    /// The subnet's directed broadcast address.
    pub fn broadcast(&self) -> Ipv4Addr {
        Ipv4Addr::from(u32::from(self.addr) | !self.mask())
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Route4 {
    pub target: Prefix4,
    /// Gateway inside the network; `None` for an on-link route.
    pub via: Option<Ipv4Addr>,
}

/// What the bridge needs to know about one joined network.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NetState {
    pub nwid: u64,
    pub mac: u64,
    /// TAWC's addresses in this network, with their subnet sizes.
    pub addrs: Vec<Prefix4>,
    pub routes: Vec<Route4>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OutFrame {
    pub nwid: u64,
    pub src: u64,
    pub dst: u64,
    pub ethertype: u16,
    pub data: Vec<u8>,
}

/// The Ethernet header for an IP packet that can leave now.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Header {
    pub nwid: u64,
    pub src: u64,
    pub dst: u64,
}

struct Pending {
    packets: Vec<Vec<u8>>,
    since: i64,
    last_request: i64,
    /// Our address the ARP request goes out from.
    spa: Ipv4Addr,
}

/// UDP and then TCP to this address and port are the self-test's marker:
/// noted and dropped, never forwarded.
pub const SELFTEST_DST: Ipv4Addr = Ipv4Addr::new(192, 0, 2, 1);
pub const SELFTEST_PORT: u16 = 9;
const TCP: u8 = 6;
const UDP: u8 = 17;

#[derive(Default)]
pub struct Bridge {
    nets: HashMap<u64, NetState>,
    /// Networks the tunnel carries. Others are joined but get no traffic.
    in_tunnel: HashSet<u64>,
    /// Carried networks that may use their default route.
    route_all: HashSet<u64>,
    /// Last frame from each MAC, per network.
    heard: HashMap<(u64, u64), i64>,
    /// The source of the self-test's UDP packet, until its TCP one comes.
    selftest_udp: Option<Ipv4Addr>,
    /// Last self-test seen whole: its source and when.
    selftest: Option<(Ipv4Addr, i64)>,
    arp: HashMap<(u64, Ipv4Addr), (u64, i64)>,
    pending: HashMap<(u64, Ipv4Addr), Pending>,
}

impl Bridge {
    pub fn set_net(&mut self, net: NetState) {
        let nwid = net.nwid;
        if self.nets.get(&nwid).is_some_and(|old| old.mac != net.mac) {
            self.forget(nwid);
        }
        self.nets.insert(nwid, net);
    }

    pub fn remove_net(&mut self, nwid: u64) {
        self.nets.remove(&nwid);
        self.forget(nwid);
    }

    fn forget(&mut self, nwid: u64) {
        self.arp.retain(|(n, _), _| *n != nwid);
        self.heard.retain(|(n, _), _| *n != nwid);
        self.pending.retain(|(n, _), _| *n != nwid);
    }

    /// Which carried networks may forward to their exit node.
    pub fn set_route_all(&mut self, nets: impl IntoIterator<Item = u64>) {
        self.route_all = nets.into_iter().collect();
    }

    /// The exit node of a route-all network: its default route's gateway.
    pub fn exit_of(&self, nwid: u64) -> Option<Ipv4Addr> {
        if !self.route_all.contains(&nwid) {
            return None;
        }
        let net = self.nets.get(&nwid)?;
        net.routes.iter().find(|r| r.target.bits == 0).and_then(|r| r.via)
    }

    /// When the exit node last sent anything (its MAC learned by ARP).
    pub fn exit_heard(&self, nwid: u64) -> Option<i64> {
        let exit = self.exit_of(nwid)?;
        let (mac, _) = self.arp.get(&(nwid, exit))?;
        self.heard.get(&(nwid, *mac)).copied()
    }

    /// The last whole self-test's source and time.
    pub fn selftest(&self) -> Option<(Ipv4Addr, i64)> {
        self.selftest
    }

    /// The carried route-all networks that have an exit node.
    pub fn exits(&self) -> Vec<u64> {
        self.route_all.iter().copied().filter(|n| self.in_tunnel.contains(n) && self.exit_of(*n).is_some()).collect()
    }

    /// An ARP request to a route-all network's exit node: the answers keep
    /// [`exit_heard`](Self::exit_heard) fresh even when nothing else flows.
    pub fn probe_exit(&self, nwid: u64) -> Option<OutFrame> {
        let (exit, net) = (self.exit_of(nwid)?, self.nets.get(&nwid)?);
        let spa = net.addrs.iter().find(|p| p.contains(exit)).or(net.addrs.first())?.addr;
        Some(arp_request(nwid, net.mac, spa, exit))
    }

    pub fn set_in_tunnel(&mut self, nets: impl IntoIterator<Item = u64>) {
        self.in_tunnel = nets.into_iter().collect();
        let keep = self.in_tunnel.clone();
        self.pending.retain(|(n, _), _| keep.contains(n));
    }

    pub fn net(&self, nwid: u64) -> Option<&NetState> {
        self.nets.get(&nwid)
    }

    /// True when `ip` is inside a joined network's subnet or on-link route.
    pub fn covers(&self, ip: Ipv4Addr) -> bool {
        self.nets.values().any(|n| {
            n.addrs.iter().any(|p| p.contains(ip)) || n.routes.iter().any(|r| r.via.is_none() && r.target.contains(ip))
        })
    }

    /// Multicast groups to subscribe in `nwid`: the ARP group of each of
    /// TAWC's addresses (ZeroTier delivers broadcast ARP by target IP).
    pub fn subscriptions(&self, nwid: u64) -> Vec<(u64, u32)> {
        self.nets
            .get(&nwid)
            .map(|n| n.addrs.iter().map(|p| (BROADCAST_MAC, u32::from(p.addr))).collect())
            .unwrap_or_default()
    }

    /// The network a packet from the tunnel belongs to: the one owning its
    /// source address, else the one with the longest route to its
    /// destination.
    fn net_for(&self, src: Ipv4Addr, dst: Ipv4Addr) -> Option<&NetState> {
        let carried = || self.nets.values().filter(|n| self.in_tunnel.contains(&n.nwid));
        if let Some(n) = carried().find(|n| n.addrs.iter().any(|p| p.addr == src)) {
            return Some(n);
        }
        carried()
            .filter_map(|n| best_route(n, dst, false).map(|r| (r.target.bits, n)))
            .max_by_key(|(bits, _)| *bits)
            .map(|(_, n)| n)
    }

    /// An IP packet read from the tunnel: the header to send it with, or
    /// nothing when it's dropped or waits for an ARP answer. The request
    /// for that goes to `out`.
    pub fn from_tunnel(&mut self, pkt: &[u8], now: i64, out: &mut Vec<OutFrame>) -> Option<Header> {
        let (src, dst) = ipv4_addrs(pkt)?;
        if dst == SELFTEST_DST {
            match dst_port(pkt) {
                Some((UDP, SELFTEST_PORT)) => {
                    self.selftest_udp = Some(src);
                    return None;
                }
                Some((TCP, SELFTEST_PORT)) => {
                    if self.selftest_udp.take() == Some(src) {
                        self.selftest = Some((src, now));
                    }
                    return None;
                }
                _ => {}
            }
        }
        // Decide with the network borrowed, then touch the tables.
        let (nwid, mac, hop, spa) = {
            let net = self.net_for(src, dst)?;
            let (nwid, mac) = (net.nwid, net.mac);
            if dst.is_broadcast() || net.addrs.iter().any(|p| p.bits < 32 && p.broadcast() == dst) {
                return Some(Header { nwid, src: mac, dst: BROADCAST_MAC });
            }
            if dst.is_multicast() {
                return Some(Header { nwid, src: mac, dst: multicast_mac(dst) });
            }
            let default_ok = self.route_all.contains(&nwid) && net.addrs.iter().any(|p| p.addr == src);
            let route = best_route(net, dst, default_ok)?;
            let hop = route.via.unwrap_or(dst);
            let spa = net.addrs.iter().find(|p| p.contains(hop)).or(net.addrs.first()).map(|p| p.addr)?;
            (nwid, mac, hop, spa)
        };

        if let Some(&(hop_mac, seen)) = self.arp.get(&(nwid, hop)) {
            if now - seen < ARP_TTL_MS {
                return Some(Header { nwid, src: mac, dst: hop_mac });
            }
        }
        let p = self.pending.entry((nwid, hop)).or_insert(Pending {
            packets: Vec::new(),
            since: now,
            last_request: i64::MIN,
            spa,
        });
        if p.packets.len() < PENDING_MAX {
            p.packets.push(pkt.to_vec());
        }
        if now.saturating_sub(p.last_request) >= ARP_RETRY_MS {
            p.last_request = now;
            out.push(arp_request(nwid, mac, spa, hop));
        }
        None
    }

    /// A frame ZeroTier delivered for `nwid`. True when `data` is an IP
    /// packet for the tunnel; frames to send are added to `out`.
    pub fn from_zerotier(
        &mut self,
        nwid: u64,
        src_mac: u64,
        ethertype: u16,
        data: &[u8],
        now: i64,
        out: &mut Vec<OutFrame>,
    ) -> bool {
        // By field, so that `heard` can change while `net` is borrowed.
        let Some(net) = self.nets.get(&nwid).filter(|_| self.in_tunnel.contains(&nwid)) else { return false };
        self.heard.insert((nwid, src_mac), now);
        match ethertype {
            ETH_ARP => {
                let Some(arp) = Arp::parse(data) else { return false };
                let our_mac = net.mac;
                let ours = net.addrs.iter().any(|p| p.addr == arp.tpa);
                if arp.op == 1 && ours {
                    out.push(OutFrame {
                        nwid,
                        src: our_mac,
                        dst: arp.sha,
                        ethertype: ETH_ARP,
                        data: Arp { op: 2, sha: our_mac, spa: arp.tpa, tha: arp.sha, tpa: arp.spa }.build(),
                    });
                }
                if arp.op == 2 || ours {
                    self.learn(nwid, arp.spa, arp.sha, now, out);
                }
                false
            }
            ETH_IPV4 => {
                let Some((src, dst)) = ipv4_addrs(data) else { return false };
                let for_us = net.addrs.iter().any(|p| p.addr == dst || (p.bits < 32 && p.broadcast() == dst))
                    || dst.is_broadcast()
                    || dst.is_multicast();
                let on_link = net.addrs.iter().any(|p| p.contains(src));
                if on_link {
                    self.learn(nwid, src, src_mac, now, out);
                }
                for_us
            }
            _ => false,
        }
    }

    /// Records `ip` at `mac` and releases packets that waited for it.
    fn learn(&mut self, nwid: u64, ip: Ipv4Addr, mac: u64, now: i64, out: &mut Vec<OutFrame>) {
        if mac == BROADCAST_MAC || mac == 0 || ip.is_unspecified() {
            return;
        }
        self.arp.insert((nwid, ip), (mac, now));
        let Some(p) = self.pending.remove(&(nwid, ip)) else { return };
        let Some(our_mac) = self.nets.get(&nwid).map(|n| n.mac) else { return };
        out.extend(p.packets.into_iter().map(|data| OutFrame { nwid, src: our_mac, dst: mac, ethertype: ETH_IPV4, data }));
    }

    /// Expires old entries and resends ARP requests still waiting.
    pub fn tick(&mut self, now: i64) -> Vec<OutFrame> {
        self.arp.retain(|_, (_, seen)| now - *seen < ARP_TTL_MS);
        self.heard.retain(|_, t| now - *t < ARP_TTL_MS);
        self.pending.retain(|_, p| now - p.since < PENDING_TTL_MS);
        let mut out = Vec::new();
        for ((nwid, hop), p) in self.pending.iter_mut() {
            if now.saturating_sub(p.last_request) >= ARP_RETRY_MS {
                if let Some(net) = self.nets.get(nwid) {
                    p.last_request = now;
                    out.push(arp_request(*nwid, net.mac, p.spa, *hop));
                }
            }
        }
        out
    }
}

/// Longest matching route; default routes only when [`default_ok`].
fn best_route(net: &NetState, dst: Ipv4Addr, default_ok: bool) -> Option<Route4> {
    let on_link = net.addrs.iter().map(|p| Route4 { target: *p, via: None });
    net.routes
        .iter()
        .copied()
        .chain(on_link)
        .filter(|r| (r.target.bits > 0 || default_ok) && r.target.contains(dst))
        .max_by_key(|r| r.target.bits)
}

/// The protocol and destination port of a TCP or UDP packet.
fn dst_port(pkt: &[u8]) -> Option<(u8, u16)> {
    let ihl = usize::from(pkt[0] & 0x0f) * 4;
    if pkt.len() < ihl + 4 || !matches!(pkt[9], TCP | UDP) {
        return None;
    }
    Some((pkt[9], u16::from_be_bytes([pkt[ihl + 2], pkt[ihl + 3]])))
}

fn ipv4_addrs(pkt: &[u8]) -> Option<(Ipv4Addr, Ipv4Addr)> {
    if pkt.len() < 20 || pkt[0] >> 4 != 4 {
        return None;
    }
    let src = Ipv4Addr::new(pkt[12], pkt[13], pkt[14], pkt[15]);
    let dst = Ipv4Addr::new(pkt[16], pkt[17], pkt[18], pkt[19]);
    Some((src, dst))
}

fn arp_request(nwid: u64, mac: u64, spa: Ipv4Addr, tpa: Ipv4Addr) -> OutFrame {
    OutFrame {
        nwid,
        src: mac,
        dst: BROADCAST_MAC,
        ethertype: ETH_ARP,
        data: Arp { op: 1, sha: mac, spa, tha: 0, tpa }.build(),
    }
}

/// 01:00:5e plus the low 23 bits of the group (RFC 1112).
pub fn multicast_mac(ip: Ipv4Addr) -> u64 {
    0x0100_5e00_0000 | u64::from(u32::from(ip) & 0x007f_ffff)
}

pub fn mac_bytes(mac: u64) -> [u8; 6] {
    let b = mac.to_be_bytes();
    [b[2], b[3], b[4], b[5], b[6], b[7]]
}

pub fn mac_from_bytes(b: &[u8]) -> u64 {
    b.iter().take(6).fold(0u64, |acc, &x| (acc << 8) | u64::from(x))
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Arp {
    pub op: u16,
    pub sha: u64,
    pub spa: Ipv4Addr,
    pub tha: u64,
    pub tpa: Ipv4Addr,
}

impl Arp {
    pub fn parse(d: &[u8]) -> Option<Arp> {
        if d.len() < 28 || d[0..2] != [0, 1] || d[2..4] != [8, 0] || d[4] != 6 || d[5] != 4 {
            return None;
        }
        Some(Arp {
            op: u16::from_be_bytes([d[6], d[7]]),
            sha: mac_from_bytes(&d[8..14]),
            spa: Ipv4Addr::new(d[14], d[15], d[16], d[17]),
            tha: mac_from_bytes(&d[18..24]),
            tpa: Ipv4Addr::new(d[24], d[25], d[26], d[27]),
        })
    }

    pub fn build(&self) -> Vec<u8> {
        let mut d = Vec::with_capacity(28);
        d.extend_from_slice(&[0, 1, 8, 0, 6, 4]);
        d.extend_from_slice(&self.op.to_be_bytes());
        d.extend_from_slice(&mac_bytes(self.sha));
        d.extend_from_slice(&self.spa.octets());
        d.extend_from_slice(&mac_bytes(self.tha));
        d.extend_from_slice(&self.tpa.octets());
        d
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NW: u64 = 0x8056_c2e2_1c00_0001;
    const OUR_MAC: u64 = 0x32aa_bbcc_dd01;
    const PEER_MAC: u64 = 0x32aa_bbcc_dd02;
    const GW_MAC: u64 = 0x32aa_bbcc_dd03;

    /// Everything `pkt` leads to, as frames.
    fn from_tunnel(b: &mut Bridge, pkt: &[u8], now: i64) -> Vec<OutFrame> {
        let mut out = Vec::new();
        if let Some(h) = b.from_tunnel(pkt, now, &mut out) {
            out.push(frame(h.nwid, h.src, h.dst, pkt));
        }
        out
    }

    /// Whether the tunnel gets the packet, and the frames to send.
    fn from_zerotier(b: &mut Bridge, src_mac: u64, ethertype: u16, data: &[u8], now: i64) -> (bool, Vec<OutFrame>) {
        let mut out = Vec::new();
        let tun = b.from_zerotier(NW, src_mac, ethertype, data, now, &mut out);
        (tun, out)
    }

    fn frame(nwid: u64, src: u64, dst: u64, pkt: &[u8]) -> OutFrame {
        OutFrame { nwid, src, dst, ethertype: ETH_IPV4, data: pkt.to_vec() }
    }

    fn ip(s: &str) -> Ipv4Addr {
        s.parse().unwrap()
    }

    fn bridge() -> Bridge {
        let mut b = Bridge::default();
        b.set_net(NetState {
            nwid: NW,
            mac: OUR_MAC,
            addrs: vec![Prefix4::new(ip("10.147.17.5"), 24)],
            routes: vec![
                Route4 { target: Prefix4::new(ip("10.147.17.0"), 24), via: None },
                Route4 { target: Prefix4::new(ip("192.168.1.0"), 24), via: Some(ip("10.147.17.1")) },
            ],
        });
        b.set_in_tunnel([NW]);
        b
    }

    fn ipv4(src: &str, dst: &str) -> Vec<u8> {
        let mut p = vec![0u8; 28];
        p[0] = 0x45;
        p[12..16].copy_from_slice(&ip(src).octets());
        p[16..20].copy_from_slice(&ip(dst).octets());
        p
    }

    #[test]
    fn answers_arp_for_our_address() {
        let mut b = bridge();
        let req = Arp { op: 1, sha: PEER_MAC, spa: ip("10.147.17.9"), tha: 0, tpa: ip("10.147.17.5") };
        let (tun, out) = from_zerotier(&mut b, PEER_MAC, ETH_ARP, &req.build(), 0);
        assert!(!tun);
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].dst, PEER_MAC);
        let reply = Arp::parse(&out[0].data).unwrap();
        assert_eq!(reply, Arp { op: 2, sha: OUR_MAC, spa: ip("10.147.17.5"), tha: PEER_MAC, tpa: ip("10.147.17.9") });
    }

    #[test]
    fn ignores_arp_for_other_addresses() {
        let mut b = bridge();
        let req = Arp { op: 1, sha: PEER_MAC, spa: ip("10.147.17.9"), tha: 0, tpa: ip("10.147.17.7") };
        let (_, out) = from_zerotier(&mut b, PEER_MAC, ETH_ARP, &req.build(), 0);
        assert!(out.is_empty());
    }

    #[test]
    fn queues_until_arp_reply() {
        let mut b = bridge();
        let pkt = ipv4("10.147.17.5", "10.147.17.9");
        let out = from_tunnel(&mut b, &pkt, 0);
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].dst, BROADCAST_MAC);
        let req = Arp::parse(&out[0].data).unwrap();
        assert_eq!((req.op, req.spa, req.tpa), (1, ip("10.147.17.5"), ip("10.147.17.9")));

        // A second packet waits without a second request.
        assert!(from_tunnel(&mut b, &pkt, 10).is_empty());

        let reply = Arp { op: 2, sha: PEER_MAC, spa: ip("10.147.17.9"), tha: OUR_MAC, tpa: ip("10.147.17.5") };
        let (_, out) = from_zerotier(&mut b, PEER_MAC, ETH_ARP, &reply.build(), 20);
        assert_eq!(out.len(), 2);
        assert!(out.iter().all(|f| f.dst == PEER_MAC && f.ethertype == ETH_IPV4 && f.data == pkt));

        // Now known: straight out.
        let out = from_tunnel(&mut b, &pkt, 30);
        assert_eq!(out, vec![frame(NW, OUR_MAC, PEER_MAC, &pkt)]);
    }

    #[test]
    fn routes_via_gateway() {
        let mut b = bridge();
        let pkt = ipv4("10.147.17.5", "192.168.1.20");
        let out = from_tunnel(&mut b, &pkt, 0);
        assert_eq!(Arp::parse(&out[0].data).unwrap().tpa, ip("10.147.17.1"));
        let reply = Arp { op: 2, sha: GW_MAC, spa: ip("10.147.17.1"), tha: OUR_MAC, tpa: ip("10.147.17.5") };
        let (_, out) = from_zerotier(&mut b, GW_MAC, ETH_ARP, &reply.build(), 1);
        assert_eq!(out, vec![frame(NW, OUR_MAC, GW_MAC, &pkt)]);
    }

    #[test]
    fn drops_unrouted_and_unknown() {
        let mut b = bridge();
        assert!(from_tunnel(&mut b, &ipv4("10.147.17.5", "8.8.8.8"), 0).is_empty());
        assert!(from_tunnel(&mut b, &[0x60; 40], 0).is_empty());
    }

    #[test]
    fn nothing_for_networks_outside_the_tunnel() {
        let mut b = bridge();
        b.set_in_tunnel([]);
        assert!(from_tunnel(&mut b, &ipv4("10.147.17.5", "10.147.17.9"), 0).is_empty());
        let req = Arp { op: 1, sha: PEER_MAC, spa: ip("10.147.17.9"), tha: 0, tpa: ip("10.147.17.5") };
        assert!(from_zerotier(&mut b, PEER_MAC, ETH_ARP, &req.build(), 0).1.is_empty());
    }

    #[test]
    fn delivers_ipv4_for_us_and_learns_sender() {
        let mut b = bridge();
        let pkt = ipv4("10.147.17.9", "10.147.17.5");
        let (tun, _) = from_zerotier(&mut b, PEER_MAC, ETH_IPV4, &pkt, 0);
        assert!(tun);
        // Learned from the packet: the reply needs no ARP.
        let back = ipv4("10.147.17.5", "10.147.17.9");
        assert_eq!(from_tunnel(&mut b, &back, 1)[0].dst, PEER_MAC);
        let (tun, _) = from_zerotier(&mut b, PEER_MAC, ETH_IPV4, &ipv4("10.147.17.9", "10.147.17.8"), 2);
        assert!(!tun);
    }

    #[test]
    fn broadcast_and_multicast() {
        let mut b = bridge();
        let out = from_tunnel(&mut b, &ipv4("10.147.17.5", "10.147.17.255"), 0);
        assert_eq!(out[0].dst, BROADCAST_MAC);
        let out = from_tunnel(&mut b, &ipv4("10.147.17.5", "224.0.0.251"), 0);
        assert_eq!(out[0].dst, 0x0100_5e00_00fb);
    }

    #[test]
    fn resends_and_expires_requests() {
        let mut b = bridge();
        from_tunnel(&mut b, &ipv4("10.147.17.5", "10.147.17.9"), 0);
        assert!(b.tick(500).is_empty());
        assert_eq!(b.tick(1_000).len(), 1);
        assert!(b.tick(PENDING_TTL_MS + 1).is_empty());
    }

    #[test]
    fn arp_subscriptions() {
        let b = bridge();
        assert_eq!(b.subscriptions(NW), vec![(BROADCAST_MAC, 0x0a93_1105)]);
    }

    fn route_all_bridge() -> Bridge {
        let mut b = bridge();
        let mut net = b.net(NW).unwrap().clone();
        net.routes.push(Route4 { target: Prefix4::new(ip("0.0.0.0"), 0), via: Some(ip("10.147.17.1")) });
        b.set_net(net);
        b
    }

    #[test]
    fn default_route_only_for_route_all() {
        let mut b = route_all_bridge();
        let pkt = ipv4("10.147.17.5", "8.8.8.8");
        assert!(from_tunnel(&mut b, &pkt, 0).is_empty(), "not route-all: default route ignored");
        assert_eq!(b.exit_of(NW), None);

        b.set_route_all([NW]);
        assert_eq!(b.exit_of(NW), Some(ip("10.147.17.1")));
        let out = from_tunnel(&mut b, &pkt, 0);
        assert_eq!(Arp::parse(&out[0].data).unwrap().tpa, ip("10.147.17.1"));
        // Not from one of our addresses: never forwarded to the exit.
        assert!(from_tunnel(&mut b, &ipv4("192.168.1.50", "8.8.8.8"), 0).is_empty());
    }

    #[test]
    fn exit_probes_and_liveness() {
        let mut b = route_all_bridge();
        b.set_route_all([NW]);
        assert_eq!(b.exits(), [NW]);
        let probe = b.probe_exit(NW).unwrap();
        assert_eq!(Arp::parse(&probe.data).unwrap().tpa, ip("10.147.17.1"));
        assert_eq!(b.exit_heard(NW), None);
        let reply = Arp { op: 2, sha: GW_MAC, spa: ip("10.147.17.1"), tha: OUR_MAC, tpa: ip("10.147.17.5") };
        from_zerotier(&mut b, GW_MAC, ETH_ARP, &reply.build(), 500);
        assert_eq!(b.exit_heard(NW), Some(500));
        // Internet replies from the exit count too.
        from_zerotier(&mut b, GW_MAC, ETH_IPV4, &ipv4("8.8.8.8", "10.147.17.5"), 900);
        assert_eq!(b.exit_heard(NW), Some(900));
    }

    #[test]
    fn selftest_marker_is_noted_and_dropped() {
        let mut b = route_all_bridge();
        b.set_route_all([NW]);
        let mut pkt = ipv4("10.147.17.5", "192.0.2.1");
        pkt[9] = 17;
        pkt[22] = 0;
        pkt[23] = 9;
        assert!(from_tunnel(&mut b, &pkt, 41).is_empty());
        assert_eq!(b.selftest(), None, "UDP alone isn't enough");
        pkt[9] = 6;
        assert!(from_tunnel(&mut b, &pkt, 42).is_empty());
        assert_eq!(b.selftest(), Some((ip("10.147.17.5"), 42)));
        // TCP's repeated tries don't count as another test.
        assert!(from_tunnel(&mut b, &pkt, 43).is_empty());
        assert_eq!(b.selftest(), Some((ip("10.147.17.5"), 42)));
    }

    #[test]
    fn prefix_math() {
        let p = Prefix4::new(ip("10.147.17.5"), 24);
        assert!(p.contains(ip("10.147.17.200")));
        assert!(!p.contains(ip("10.147.18.1")));
        assert_eq!(p.broadcast(), ip("10.147.17.255"));
        assert!(Prefix4::new(ip("0.0.0.0"), 0).contains(ip("8.8.8.8")));
        assert_eq!(mac_from_bytes(&mac_bytes(OUR_MAC)), OUR_MAC);
    }
}
