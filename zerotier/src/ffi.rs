#![allow(dead_code)] // The whole shim surface; later releases use the rest.

//! Declarations matching `src/shim.cpp`, the flat C API over the
//! ZeroTierOne core. Layouts here must stay in step with the structs
//! there; `shim_layout` in the tests checks the sizes the shim reports.

use std::ffi::{c_char, c_int, c_uint, c_ulong, c_void};

pub const MAX_NAME: usize = 128; // ZT_MAX_NETWORK_SHORT_NAME_LENGTH + 1
pub const MAX_ADDRS: usize = 32; // ZT_MAX_ZT_ASSIGNED_ADDRESSES
pub const MAX_ROUTES: usize = 128; // ZT_MAX_NETWORK_ROUTES
pub const MAX_DNS: usize = 4; // ZT_MAX_DNS_SERVERS

#[repr(C)]
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub struct TztAddr {
    /// 4, 6, or 0 for none.
    pub family: u8,
    pub pad: u8,
    /// Port, or prefix bits for assigned addresses and route targets.
    pub port: u16,
    pub ip: [u8; 16],
}

#[repr(C)]
#[derive(Clone, Copy, Default, Debug)]
pub struct TztRoute {
    pub target: TztAddr,
    pub via: TztAddr,
    pub flags: u16,
    pub metric: u16,
}

#[repr(C)]
pub struct TztNetinfo {
    pub nwid: u64,
    pub mac: u64,
    pub name: [c_char; MAX_NAME],
    pub status: c_int,
    pub kind: c_int,
    pub mtu: c_uint,
    pub broadcast: c_int,
    pub addr_count: c_uint,
    pub addrs: [TztAddr; MAX_ADDRS],
    pub route_count: c_uint,
    pub routes: [TztRoute; MAX_ROUTES],
    pub dns_domain: [c_char; 128],
    pub dns_count: c_uint,
    pub dns: [TztAddr; MAX_DNS],
}

#[repr(C)]
pub struct TztCallbacks {
    pub ctx: *mut c_void,
    pub state_get: extern "C" fn(*mut c_void, c_int, u64, u64, *mut c_void, c_uint) -> c_int,
    pub state_put: extern "C" fn(*mut c_void, c_int, u64, u64, *const c_void, c_int),
    pub wire_send: extern "C" fn(*mut c_void, i64, *const TztAddr, *const c_void, c_uint, c_uint) -> c_int,
    pub frame: extern "C" fn(*mut c_void, u64, u64, u64, c_uint, *const c_void, c_uint),
    pub net_config: extern "C" fn(*mut c_void, u64, c_int, *const TztNetinfo),
    pub event: extern "C" fn(*mut c_void, c_int),
    pub path_check: extern "C" fn(*mut c_void, *const TztAddr) -> c_int,
}

extern "C" {
    pub fn tzt_node_new(callbacks: *const TztCallbacks, now: i64, rc: *mut c_int) -> *mut c_void;
    pub fn tzt_node_delete(node: *mut c_void);
    pub fn tzt_process_wire(node: *mut c_void, now: i64, sock: i64, from: *const TztAddr, data: *const c_void, len: c_uint, next: *mut i64) -> c_int;
    pub fn tzt_process_frame(node: *mut c_void, now: i64, nwid: u64, src: u64, dst: u64, ethertype: c_uint, data: *const c_void, len: c_uint, next: *mut i64) -> c_int;
    pub fn tzt_process_background(node: *mut c_void, now: i64, next: *mut i64) -> c_int;
    pub fn tzt_join(node: *mut c_void, nwid: u64) -> c_int;
    /// Asks the network's controller for its current configuration now.
    pub fn tzt_request_config(node: *mut c_void, nwid: u64);
    pub fn tzt_leave(node: *mut c_void, nwid: u64) -> c_int;
    pub fn tzt_multicast_subscribe(node: *mut c_void, nwid: u64, mac: u64, adi: c_ulong) -> c_int;
    pub fn tzt_multicast_unsubscribe(node: *mut c_void, nwid: u64, mac: u64, adi: c_ulong) -> c_int;
    pub fn tzt_address(node: *mut c_void) -> u64;
    pub fn tzt_online(node: *mut c_void) -> c_int;
    pub fn tzt_network_info(node: *mut c_void, nwid: u64, out: *mut TztNetinfo) -> c_int;
    pub fn tzt_peer_latency(node: *mut c_void, address: u64) -> c_int;
    pub fn tzt_add_local_address(node: *mut c_void, addr: *const TztAddr) -> c_int;
    pub fn tzt_clear_local_addresses(node: *mut c_void);
    /// The core encrypts with the CPU's AES instructions.
    pub fn tzt_hardware_aes() -> c_int;
    pub fn tzt_netinfo_size() -> c_uint;
}

/// `ZT_StateObjectType`.
pub mod state {
    pub const IDENTITY_PUBLIC: i32 = 1;
    pub const IDENTITY_SECRET: i32 = 2;
    pub const PLANET: i32 = 3;
    pub const MOON: i32 = 4;
    pub const PEER: i32 = 5;
    pub const NETWORK_CONFIG: i32 = 6;
}

/// `ZT_VirtualNetworkConfigOperation`.
pub mod op {
    pub const UP: i32 = 1;
    pub const CONFIG_UPDATE: i32 = 2;
    pub const DOWN: i32 = 3;
    pub const DESTROY: i32 = 4;
}

/// `ZT_Event`.
pub mod event {
    pub const UP: i32 = 0;
    pub const OFFLINE: i32 = 1;
    pub const ONLINE: i32 = 2;
    pub const DOWN: i32 = 3;
    pub const IDENTITY_COLLISION: i32 = 4;
}

/// `ZT_VirtualNetworkStatus` as shown to the app.
pub fn status_name(status: i32) -> &'static str {
    match status {
        0 => "REQUESTING_CONFIGURATION",
        1 => "OK",
        2 => "ACCESS_DENIED",
        3 => "NOT_FOUND",
        4 => "PORT_ERROR",
        5 => "CLIENT_TOO_OLD",
        6 => "AUTHENTICATION_REQUIRED",
        _ => "UNKNOWN",
    }
}
