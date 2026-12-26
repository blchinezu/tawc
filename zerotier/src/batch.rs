//! Several UDP datagrams per system call. Received ones are read into
//! buffers used again and again; ones to send are collected while the
//! tunnel has more packets waiting and leave together. Either way one that
//! comes alone is handled at once.

use std::ffi::{c_int, c_void};
use std::io;
use std::mem::{size_of, zeroed};
use std::os::fd::RawFd;
use std::ptr::null_mut;

/// Datagrams per receive call.
pub const RECV_MAX: usize = 32;
/// Above the core's largest packet (`ZT_PROTO_MAX_PACKET_LENGTH`, 10024),
/// so that one cut off here is one the core drops anyway.
const RECV_SLOT: usize = 10 * 1024;
/// Datagrams per send call: 8 full frames of two fragments each, so that
/// the first waits only a fraction of a millisecond for the last.
pub const SEND_MAX: usize = 16;
/// The core's fragments are at most 1432 bytes; larger ones go alone.
const SEND_SLOT: usize = 1536;

pub type Addr = (libc::sockaddr_storage, libc::socklen_t);

/// The buffers of one `recvmmsg` or `sendmmsg` call. The headers point into
/// the other vectors, which never grow or move after `new`.
struct Slots {
    data: Vec<u8>,
    size: usize,
    names: Vec<libc::sockaddr_storage>,
    _iovs: Vec<libc::iovec>,
    msgs: Vec<libc::mmsghdr>,
}

impl Slots {
    fn new(count: usize, size: usize) -> Self {
        let mut data = vec![0u8; count * size];
        let mut names: Vec<libc::sockaddr_storage> = vec![unsafe { zeroed() }; count];
        let (base, name) = (data.as_mut_ptr(), names.as_mut_ptr());
        let mut iovs: Vec<libc::iovec> = (0..count)
            .map(|i| libc::iovec { iov_base: unsafe { base.add(i * size) } as *mut c_void, iov_len: size })
            .collect();
        let iov = iovs.as_mut_ptr();
        let msgs = (0..count)
            .map(|i| {
                let mut m: libc::mmsghdr = unsafe { zeroed() };
                m.msg_hdr.msg_name = unsafe { name.add(i) } as *mut c_void;
                m.msg_hdr.msg_iov = unsafe { iov.add(i) };
                m.msg_hdr.msg_iovlen = 1;
                m
            })
            .collect();
        Slots { data, size, names, _iovs: iovs, msgs }
    }
}

/// Datagrams received by one call.
pub struct Inbox {
    slots: Slots,
}

impl Inbox {
    pub fn new() -> Self {
        Inbox { slots: Slots::new(RECV_MAX, RECV_SLOT) }
    }

    /// Reads what waits at the (non-blocking) socket, up to [`RECV_MAX`].
    /// Fewer means it's empty, or in error: the next call tells.
    pub fn recv(&mut self, fd: RawFd) -> usize {
        for m in &mut self.slots.msgs {
            m.msg_hdr.msg_namelen = size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        }
        let n = unsafe { libc::recvmmsg(fd, self.slots.msgs.as_mut_ptr(), RECV_MAX as _, 0, null_mut()) };
        if n >= 0 {
            return n as usize;
        }
        if io::Error::last_os_error().kind() == io::ErrorKind::WouldBlock {
            return 0;
        }
        // The socket's pending error is cleared now; there may be data too.
        let m = &mut self.slots.msgs[0];
        let n = unsafe {
            libc::recvfrom(fd, self.slots.data.as_mut_ptr() as *mut c_void, RECV_SLOT, 0, m.msg_hdr.msg_name as *mut libc::sockaddr, &mut m.msg_hdr.msg_namelen)
        };
        m.msg_len = n.max(0) as _;
        usize::from(n >= 0)
    }

    /// The `i`th datagram of the last call.
    pub fn get(&self, i: usize) -> (&libc::sockaddr_storage, &[u8]) {
        let len = (self.slots.msgs[i].msg_len as usize).min(self.slots.size);
        (&self.slots.names[i], &self.slots.data[i * self.slots.size..][..len])
    }
}

/// Datagrams waiting to be sent by one call.
pub struct Outbox {
    slots: Slots,
    fd: RawFd,
    len: usize,
}

impl Outbox {
    pub fn new() -> Self {
        Outbox { slots: Slots::new(SEND_MAX, SEND_SLOT), fd: -1, len: 0 }
    }

    /// Takes a datagram along. False when it doesn't fit: the caller sends
    /// what waits first, then this one.
    pub fn push(&mut self, fd: RawFd, to: &Addr, data: &[u8]) -> bool {
        if self.len == SEND_MAX || data.len() > SEND_SLOT || (self.len > 0 && fd != self.fd) {
            return false;
        }
        let i = self.len;
        self.slots.data[i * SEND_SLOT..][..data.len()].copy_from_slice(data);
        self.slots.names[i] = to.0;
        let h = &mut self.slots.msgs[i].msg_hdr;
        h.msg_namelen = to.1;
        unsafe { (*h.msg_iov).iov_len = data.len() };
        self.fd = fd;
        self.len += 1;
        true
    }

    /// Sends what waits, in order. One the kernel refuses is dropped, as a
    /// `sendto` of its own would have been, and handed to `failed`.
    pub fn flush(&mut self, mut failed: impl FnMut(&Addr, &io::Error)) {
        let mut at = 0;
        while at < self.len {
            let n = unsafe { libc::sendmmsg(self.fd, self.slots.msgs.as_mut_ptr().add(at), (self.len - at) as _, 0) };
            if n > 0 {
                at += n as usize;
                continue;
            }
            // The error is the first one's. Alone it may still go: the
            // kernel also reports what an earlier datagram ran into.
            let e = io::Error::last_os_error();
            let sent = e.kind() != io::ErrorKind::WouldBlock && self.send_alone(at);
            if !sent {
                failed(&(self.slots.names[at], self.slots.msgs[at].msg_hdr.msg_namelen), &e);
            }
            at += 1;
        }
        self.len = 0;
    }

    fn send_alone(&self, i: usize) -> bool {
        let h = &self.slots.msgs[i].msg_hdr;
        let r = unsafe { libc::sendto(self.fd, (*h.msg_iov).iov_base, (*h.msg_iov).iov_len, 0 as c_int, h.msg_name as *const libc::sockaddr, h.msg_namelen) };
        r >= 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{SocketAddr, UdpSocket};
    use std::os::fd::AsRawFd;

    fn socket() -> (UdpSocket, Addr) {
        let s = UdpSocket::bind("127.0.0.1:0").unwrap();
        s.set_nonblocking(true).unwrap();
        let SocketAddr::V4(a) = s.local_addr().unwrap() else { panic!() };
        (s, addr(a.port()))
    }

    fn addr(port: u16) -> Addr {
        let mut ss: libc::sockaddr_storage = unsafe { zeroed() };
        let sin = &mut ss as *mut _ as *mut libc::sockaddr_in;
        unsafe {
            (*sin).sin_family = libc::AF_INET as _;
            (*sin).sin_port = port.to_be();
            (*sin).sin_addr.s_addr = u32::from_ne_bytes([127, 0, 0, 1]);
        }
        (ss, size_of::<libc::sockaddr_in>() as _)
    }

    fn port(ss: &libc::sockaddr_storage) -> u16 {
        u16::from_be(unsafe { (*(ss as *const _ as *const libc::sockaddr_in)).sin_port })
    }

    #[test]
    fn many_at_once_in_order() {
        let ((a, from), (b, to)) = (socket(), socket());
        let (mut out, mut inbox) = (Outbox::new(), Inbox::new());
        let mut seen = Vec::new();
        // The buffers are used again, with other lengths.
        for round in 0..3usize {
            for i in 0..SEND_MAX {
                assert!(out.push(a.as_raw_fd(), &to, &vec![i as u8; 1 + i * 90 + round]));
            }
            assert!(!out.push(a.as_raw_fd(), &to, b"full"));
            assert_eq!(inbox.recv(b.as_raw_fd()), 0, "nothing leaves before the flush");
            out.flush(|_, e| panic!("{e}"));
            let n = inbox.recv(b.as_raw_fd());
            assert_eq!(n, SEND_MAX);
            for i in 0..n {
                let (ss, d) = inbox.get(i);
                assert_eq!(port(ss), port(&from.0));
                assert_eq!(d, &vec![i as u8; 1 + i * 90 + round][..]);
                seen.push(i);
            }
        }
        assert_eq!(seen.len(), 3 * SEND_MAX);
        out.flush(|_, _| panic!("nothing waits"));
    }

    #[test]
    fn more_than_one_call_can_take() {
        let ((a, _), (b, to)) = (socket(), socket());
        let mut inbox = Inbox::new();
        let total = RECV_MAX + 5;
        for i in 0..total {
            unsafe { libc::sendto(a.as_raw_fd(), [i as u8].as_ptr() as _, 1, 0, &to.0 as *const _ as _, to.1) };
        }
        assert_eq!(inbox.recv(b.as_raw_fd()), RECV_MAX);
        assert_eq!(inbox.get(RECV_MAX - 1).1, [RECV_MAX as u8 - 1]);
        assert_eq!(inbox.recv(b.as_raw_fd()), 5);
        assert_eq!(inbox.get(4).1, [total as u8 - 1]);
        assert_eq!(inbox.recv(b.as_raw_fd()), 0);
    }

    #[test]
    fn large_ones_and_other_sockets_go_alone() {
        let ((a, _), (c, _), (_b, to)) = (socket(), socket(), socket());
        let mut out = Outbox::new();
        assert!(!out.push(a.as_raw_fd(), &to, &[0; SEND_SLOT + 1]));
        assert!(out.push(a.as_raw_fd(), &to, &[0; SEND_SLOT]));
        assert!(!out.push(c.as_raw_fd(), &to, b"x"));
        out.flush(|_, e| panic!("{e}"));
        assert!(out.push(c.as_raw_fd(), &to, b"x"));
    }

    #[test]
    fn a_large_datagram_is_cut_to_its_slot() {
        let ((a, _), (b, to)) = (socket(), socket());
        let mut inbox = Inbox::new();
        let big = vec![7u8; RECV_SLOT + 3000];
        unsafe { libc::sendto(a.as_raw_fd(), big.as_ptr() as _, big.len(), 0, &to.0 as *const _ as _, to.1) };
        assert_eq!(inbox.recv(b.as_raw_fd()), 1);
        assert_eq!(inbox.get(0).1.len(), RECV_SLOT);
    }

    #[test]
    fn a_refused_one_does_not_stop_the_rest() {
        let ((a, _), (b, to)) = (socket(), socket());
        let mut out = Outbox::new();
        // Port 0 is invalid for sendto.
        for (i, t) in [to, addr(0), to].iter().enumerate() {
            assert!(out.push(a.as_raw_fd(), t, &[i as u8]));
        }
        let mut bad = Vec::new();
        out.flush(|t, e| bad.push((port(&t.0), e.raw_os_error())));
        assert_eq!(bad, [(0, Some(libc::EINVAL))]);
        let mut inbox = Inbox::new();
        assert_eq!(inbox.recv(b.as_raw_fd()), 2);
        assert_eq!((inbox.get(0).1, inbox.get(1).1), (&[0u8][..], &[2u8][..]));
    }

    #[test]
    fn an_old_error_costs_no_datagram() {
        // Connected to a port that was closed: the ICMP answer to the first
        // datagram is reported by a later call.
        let (a, me) = socket();
        let closed = socket().1;
        a.connect(("127.0.0.1", port(&closed.0))).unwrap();
        a.send(b"x").unwrap();
        std::thread::sleep(std::time::Duration::from_millis(50));
        let (b, to) = socket();
        let mut out = Outbox::new();
        assert!(out.push(a.as_raw_fd(), &to, b"after"));
        out.flush(|_, e| panic!("{e}"));
        let mut inbox = Inbox::new();
        assert_eq!(inbox.recv(b.as_raw_fd()), 1);
        assert_eq!((port(inbox.get(0).0), inbox.get(0).1), (port(&me.0), &b"after"[..]));
        // The same for reading: only the peer may write to a connected one.
        a.connect(("127.0.0.1", port(&to.0))).unwrap();
        unsafe { libc::sendto(b.as_raw_fd(), b"y".as_ptr() as _, 1, 0, &me.0 as *const _ as _, me.1) };
        assert_eq!(inbox.recv(a.as_raw_fd()), 1);
    }
}
