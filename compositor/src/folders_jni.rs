//! JNI for remote folders (`me.phie.tawc.folders.FolderNative`; see
//! notes/remote-folders.md): tawcroot's socket, and the file calls that
//! Java can't make or only with names that are valid text. Paths are
//! bytes. What fails is `-errno`.

use std::ffi::{CStr, CString};
use std::mem::{size_of, zeroed};

use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jlongArray};
use jni::JNIEnv;

/// `struct tawc_remote_rep` of tawcroot/include/remote.h.
const REPLY_HEAD: usize = 16;
const REPLY_DATA: usize = 4096;
/// Two paths and a bind's source, each up to PATH_MAX.
const MAX_REQUEST: usize = 16 * 1024;
/// Linux' number on every architecture; not in the libc crate for Android.
const F_SETSIG: libc::c_int = 10;

fn errno() -> jint {
    -std::io::Error::last_os_error().raw_os_error().unwrap_or(libc::EIO)
}

fn done(r: libc::c_int) -> jint {
    if r < 0 { errno() } else { 0 }
}

fn bytes(env: &JNIEnv, a: &JByteArray) -> Option<Vec<u8>> {
    env.convert_byte_array(a).ok()
}

/// Runs `f` with the paths, or answers EINVAL for one that is none.
macro_rules! paths {
    ($env:expr, $($p:ident),+ => $f:expr) => {{
        $(let Some(Ok($p)) = bytes(&$env, &$p).map(CString::new) else { return -libc::EINVAL };)+
        $f
    }};
}

fn array(env: &JNIEnv, b: &[u8]) -> jbyteArray {
    env.byte_array_from_slice(b).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_listen(env: JNIEnv, _c: JClass, name: JByteArray) -> jint {
    let Some(name) = bytes(&env, &name) else { return -libc::EINVAL };
    unsafe {
        let mut a: libc::sockaddr_un = zeroed();
        a.sun_family = libc::AF_UNIX as _;
        if name.len() >= a.sun_path.len() {
            return -libc::EINVAL;
        }
        // An abstract name: after a NUL.
        for (to, from) in a.sun_path[1..].iter_mut().zip(&name) {
            *to = *from as _;
        }
        let len = size_of::<libc::sa_family_t>() + 1 + name.len();
        let fd = libc::socket(libc::AF_UNIX, libc::SOCK_SEQPACKET | libc::SOCK_CLOEXEC, 0);
        if fd < 0 {
            return errno();
        }
        if libc::bind(fd, &a as *const _ as *const _, len as _) != 0 || libc::listen(fd, 128) != 0 {
            let e = errno();
            libc::close(fd);
            return e;
        }
        fd
    }
}

/// Only TAWC's own processes get in.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_accept(_env: JNIEnv, _c: JClass, socket: jint) -> jint {
    unsafe {
        let fd = libc::accept4(socket, std::ptr::null_mut(), std::ptr::null_mut(), libc::SOCK_CLOEXEC);
        if fd < 0 {
            return errno();
        }
        let mut who: libc::ucred = zeroed();
        let mut len = size_of::<libc::ucred>() as libc::socklen_t;
        let r = libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_PEERCRED, &mut who as *mut _ as *mut _, &mut len);
        if r != 0 || who.uid != libc::getuid() {
            libc::close(fd);
            return -libc::EPERM;
        }
        fd
    }
}

/// One request, null when there is none.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_recv(env: JNIEnv, _c: JClass, fd: jint) -> jbyteArray {
    let mut b = vec![0u8; MAX_REQUEST];
    let n = unsafe { libc::recv(fd, b.as_mut_ptr() as *mut _, b.len(), 0) };
    if n <= 0 { std::ptr::null_mut() } else { array(&env, &b[..n as usize]) }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_reply(
    env: JNIEnv,
    _c: JClass,
    fd: jint,
    rv: jlong,
    data: JByteArray,
    pass: jint,
) -> jint {
    let data = if data.is_null() { Vec::new() } else { bytes(&env, &data).unwrap_or_default() };
    if data.len() > REPLY_DATA {
        return -libc::EMSGSIZE;
    }
    let mut msg = Vec::with_capacity(REPLY_HEAD + data.len());
    msg.extend_from_slice(&rv.to_ne_bytes());
    msg.extend_from_slice(&((pass >= 0) as u32).to_ne_bytes());
    msg.extend_from_slice(&(data.len() as u32).to_ne_bytes());
    msg.extend_from_slice(&data);
    unsafe {
        let mut control = [0u64; 4];
        let mut iov = libc::iovec { iov_base: msg.as_mut_ptr() as *mut _, iov_len: msg.len() };
        let mut m: libc::msghdr = zeroed();
        m.msg_iov = &mut iov;
        m.msg_iovlen = 1;
        if pass >= 0 {
            m.msg_control = control.as_mut_ptr() as *mut _;
            m.msg_controllen = libc::CMSG_SPACE(size_of::<jint>() as _) as _;
            let c = libc::CMSG_FIRSTHDR(&m);
            (*c).cmsg_level = libc::SOL_SOCKET;
            (*c).cmsg_type = libc::SCM_RIGHTS;
            (*c).cmsg_len = libc::CMSG_LEN(size_of::<jint>() as _) as _;
            std::ptr::write_unaligned(libc::CMSG_DATA(c) as *mut jint, pass);
        }
        if libc::sendmsg(fd, &m, libc::MSG_NOSIGNAL) < 0 { errno() } else { 0 }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_close(_env: JNIEnv, _c: JClass, fd: jint) {
    unsafe { libc::close(fd) };
}

/// Wakes the thread in [`accept`]; the fd stays until it is closed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_shutdown(_env: JNIEnv, _c: JClass, fd: jint) {
    unsafe { libc::shutdown(fd, libc::SHUT_RDWR) };
}

/// Mode, size, seconds and nanoseconds of the last change, nanoseconds of the last access.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_lstat(env: JNIEnv, _c: JClass, path: JByteArray) -> jlongArray {
    let Some(Ok(path)) = bytes(&env, &path).map(CString::new) else { return std::ptr::null_mut() };
    let mut s: libc::stat = unsafe { zeroed() };
    if unsafe { libc::lstat(path.as_ptr(), &mut s) } != 0 {
        return std::ptr::null_mut();
    }
    let v: [jlong; 5] = [s.st_mode as _, s.st_size as _, s.st_mtime as _, s.st_mtime_nsec as _, s.st_atime_nsec as _];
    let Ok(a) = env.new_long_array(v.len() as _) else { return std::ptr::null_mut() };
    if env.set_long_array_region(&a, 0, &v).is_err() {
        return std::ptr::null_mut();
    }
    a.into_raw()
}

/// A file of that size that takes no room, put in place in one step:
/// made as `staging`, then renamed over `path`. `atime_ns` marks it as one
/// (`TAWC_REMOTE_HOLLOW_NS` in tawcroot/include/remote.h).
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_place(
    env: JNIEnv,
    _c: JClass,
    staging: JByteArray,
    path: JByteArray,
    size: jlong,
    mode: jint,
    atime: jlong,
    atime_ns: jlong,
    mtime: jlong,
) -> jint {
    paths!(env, staging, path => unsafe {
        let fd = libc::open(staging.as_ptr(), libc::O_CREAT | libc::O_TRUNC | libc::O_RDWR | libc::O_CLOEXEC, 0o600);
        if fd < 0 {
            return errno();
        }
        let times = [time(atime, atime_ns), time(mtime, 0)];
        let mut r = if libc::ftruncate(fd, size as _) != 0
            || libc::fchmod(fd, mode as _) != 0
            || libc::futimens(fd, times.as_ptr()) != 0
        { errno() } else { 0 };
        libc::close(fd);
        if r == 0 {
            r = done(libc::rename(staging.as_ptr(), path.as_ptr()));
        }
        if r != 0 {
            libc::unlink(staging.as_ptr());
        }
        r
    })
}

fn time(sec: jlong, nsec: jlong) -> libc::timespec {
    libc::timespec { tv_sec: sec as _, tv_nsec: nsec as _ }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_mkdir(env: JNIEnv, _c: JClass, path: JByteArray, mode: jint) -> jint {
    paths!(env, path => unsafe {
        if libc::mkdir(path.as_ptr(), mode as _) != 0 { errno() } else { done(libc::chmod(path.as_ptr(), mode as _)) }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_symlink(env: JNIEnv, _c: JClass, target: JByteArray, path: JByteArray) -> jint {
    paths!(env, target, path => done(unsafe { libc::symlink(target.as_ptr(), path.as_ptr()) }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_unlink(env: JNIEnv, _c: JClass, path: JByteArray) -> jint {
    paths!(env, path => done(unsafe { libc::unlink(path.as_ptr()) }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_rmdir(env: JNIEnv, _c: JClass, path: JByteArray) -> jint {
    paths!(env, path => done(unsafe { libc::rmdir(path.as_ptr()) }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_rename(env: JNIEnv, _c: JClass, from: JByteArray, to: JByteArray) -> jint {
    paths!(env, from, to => done(unsafe { libc::rename(from.as_ptr(), to.as_ptr()) }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_chmod(env: JNIEnv, _c: JClass, path: JByteArray, mode: jint) -> jint {
    paths!(env, path => done(unsafe { libc::chmod(path.as_ptr(), mode as _) }))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_truncate(env: JNIEnv, _c: JClass, path: JByteArray, size: jlong) -> jint {
    paths!(env, path => done(unsafe { libc::truncate(path.as_ptr(), size as _) }))
}

/// Nanoseconds may be UTIME_NOW or UTIME_OMIT. Never follows a link.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_utimens(
    env: JNIEnv,
    _c: JClass,
    path: JByteArray,
    atime: jlong,
    atime_ns: jlong,
    mtime: jlong,
    mtime_ns: jlong,
) -> jint {
    let times = [time(atime, atime_ns), time(mtime, mtime_ns)];
    paths!(env, path => done(unsafe { libc::utimensat(libc::AT_FDCWD, path.as_ptr(), times.as_ptr(), libc::AT_SYMLINK_NOFOLLOW) }))
}

/// Never through a link. `O_CLOEXEC` is added.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_open(env: JNIEnv, _c: JClass, path: JByteArray, write: jboolean) -> jint {
    let flags = if write != 0 { libc::O_RDWR } else { libc::O_RDONLY };
    paths!(env, path => {
        let fd = unsafe { libc::open(path.as_ptr(), flags | libc::O_CLOEXEC | libc::O_NOFOLLOW) };
        if fd < 0 { errno() } else { fd }
    })
}

/// Onto the disk, for good.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_sync(env: JNIEnv, _c: JClass, path: JByteArray) -> jint {
    paths!(env, path => unsafe {
        let fd = libc::open(path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW);
        if fd < 0 {
            return errno();
        }
        let r = done(libc::fsync(fd));
        libc::close(fd);
        r
    })
}

/// Whether anything has the file open for writing: then there is no read lease.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_writing(env: JNIEnv, _c: JClass, path: JByteArray) -> jboolean {
    let Some(Ok(path)) = bytes(&env, &path).map(CString::new) else { return 0 };
    unsafe {
        let fd = libc::open(path.as_ptr(), libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW);
        if fd < 0 {
            return 0;
        }
        // A program that opens it right now breaks the lease: by default that
        // is a SIGIO, which would end TAWC. SIGURG is ignored.
        libc::fcntl(fd, F_SETSIG, libc::SIGURG);
        let r = libc::fcntl(fd, libc::F_SETLEASE, libc::F_RDLCK);
        let busy = r != 0 && errno() == -libc::EAGAIN;
        if r == 0 {
            libc::fcntl(fd, libc::F_SETLEASE, libc::F_UNLCK);
        }
        libc::close(fd);
        busy as jboolean
    }
}

/// What is in the folder `path`, and with `itself` the folder too. Links are
/// removed, never followed.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_remove(env: JNIEnv, _c: JClass, path: JByteArray, itself: jboolean) {
    let Some(Ok(path)) = bytes(&env, &path).map(CString::new) else { return };
    unsafe {
        empty(libc::AT_FDCWD, &path);
        if itself != 0 && libc::unlink(path.as_ptr()) != 0 {
            libc::rmdir(path.as_ptr());
        }
    }
}

unsafe fn empty(dir: libc::c_int, name: &CStr) {
    let fd = libc::openat(dir, name.as_ptr(), libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC);
    if fd < 0 {
        return;
    }
    let d = libc::fdopendir(fd);
    if d.is_null() {
        libc::close(fd);
        return;
    }
    loop {
        let e = libc::readdir(d);
        if e.is_null() {
            break;
        }
        let name = CStr::from_ptr((*e).d_name.as_ptr());
        if matches!(name.to_bytes(), b"." | b"..") || libc::unlinkat(fd, name.as_ptr(), 0) == 0 {
            continue;
        }
        empty(fd, name);
        libc::unlinkat(fd, name.as_ptr(), libc::AT_REMOVEDIR);
    }
    libc::closedir(d);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_watchNew(_env: JNIEnv, _c: JClass) -> jint {
    let fd = unsafe { libc::inotify_init1(libc::IN_CLOEXEC) };
    if fd < 0 { errno() } else { fd }
}

/// Tells when a file in the folder was closed after writing. Its number.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_watchAdd(env: JNIEnv, _c: JClass, fd: jint, path: JByteArray) -> jint {
    paths!(env, path => {
        let w = unsafe { libc::inotify_add_watch(fd, path.as_ptr(), libc::IN_CLOSE_WRITE | libc::IN_ONLYDIR) };
        if w < 0 { errno() } else { w }
    })
}

/// Wakes the thread in `watchRead`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_watchEnd(env: JNIEnv, _c: JClass, fd: jint, path: JByteArray) -> jint {
    paths!(env, path => unsafe {
        let w = libc::inotify_add_watch(fd, path.as_ptr(), libc::IN_DELETE_SELF);
        // That a watch is gone is an event too.
        if w < 0 { errno() } else { done(libc::inotify_rm_watch(fd, w as _)) }
    })
}

/// Waits for what happens next: for each event the watch's number (4 bytes),
/// the name's length (4 bytes) and the name. Number -1: some got lost. Null
/// once the fd is no good. An empty answer after `ms` (never if negative), or
/// for an event of another kind.
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_phie_tawc_folders_FolderNative_watchRead(env: JNIEnv, _c: JClass, fd: jint, ms: jint) -> jbyteArray {
    let mut p = libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
    let r = unsafe { libc::poll(&mut p, 1, ms) };
    if r == 0 || (r < 0 && errno() == -libc::EINTR) {
        return array(&env, &[]);
    }
    if r < 0 || p.revents & libc::POLLIN == 0 {
        return std::ptr::null_mut();
    }
    let mut b = vec![0u64; 8 * 1024];
    let n = unsafe { libc::read(fd, b.as_mut_ptr() as *mut _, b.len() * 8) };
    if n <= 0 {
        return if n < 0 && errno() == -libc::EINTR { array(&env, &[]) } else { std::ptr::null_mut() };
    }
    let b = unsafe { std::slice::from_raw_parts(b.as_ptr() as *const u8, n as usize) };
    const HEAD: usize = size_of::<libc::inotify_event>();
    let mut out = Vec::new();
    let mut at = 0;
    while at + HEAD <= b.len() {
        let e: libc::inotify_event = unsafe { std::ptr::read_unaligned(b[at..].as_ptr() as *const _) };
        let name = &b[at + HEAD..(at + HEAD + e.len as usize).min(b.len())];
        let name = &name[..name.iter().position(|c| *c == 0).unwrap_or(name.len())];
        at += HEAD + e.len as usize;
        if e.mask & (libc::IN_CLOSE_WRITE | libc::IN_Q_OVERFLOW) == 0 {
            continue;
        }
        out.extend_from_slice(&e.wd.to_ne_bytes());
        out.extend_from_slice(&(name.len() as u32).to_ne_bytes());
        out.extend_from_slice(name);
    }
    array(&env, &out)
}
