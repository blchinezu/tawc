/* Hosted handler-level tests for syscalls_socket.c's sun_path budget
 * tiers (issue: tawcroot-af-unix-sun-path-budget).
 *
 * sun_path is 108 bytes including NUL. The host-absolute rendering
 * (tier 1) spends the rootfs host prefix on every translated socket
 * path, so guest paths that are fine natively can overflow. These
 * tests pin the fallback spellings:
 *
 *   tier 2 — /proc/self/fd/<base_fd>/<suffix>  (short suffix)
 *   tier 3 — /proc/self/fd/<parent_fd>/<leaf>  (long suffix; bind
 *            reserves the parent fd so getsockname/getpeername can
 *            reverse-translate the stored spelling)
 *
 * All paths here are built relative to the tmpdir rootfs, whose host
 * prefix (~/tmp/tawcroot-hosted-*) is >20 bytes — enough that a
 * 86-byte guest suffix overflows tier 1 deterministically.
 */

#include <cleat/test.h>

#include <errno.h>
#include <fcntl.h>
#include <linux/netlink.h>
#include <netinet/in.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include "hosted.h"
#include "../integration/rootfs_helpers.h"

#include "errno_neg.h"
#include "fdtab.h"
#include "path.h"
#include "sysnr.h"

/* Build "<dir>/<name repeated to `len` chars>" guest paths. */
static void fill_name(char *dst, char c, size_t len)
{
	memset(dst, c, len);
	dst[len] = '\0';
}

static void mk_sockaddr(struct sockaddr_un *sa, const char *path)
{
	memset(sa, 0, sizeof *sa);
	sa->sun_family = AF_UNIX;
	memcpy(sa->sun_path, path, strlen(path));
}

/* Like test(), but without the auto-registering constructor: the three
 * successful-bind tests below are registered conditionally in the
 * register_dynamic_tests block, so they don't run where the kernel
 * refuses to create a socket file in the test tmpdir (see there). */
#define socket_test(name) \
	static void test_##name([[maybe_unused]] TestCtx *test_ctx, \
				[[maybe_unused]] void const *_null_test_data)

/* Can we create an AF_UNIX socket *file* in TAWCROOT_TEST_TMPDIR? On a
 * real device's app context (app_data_file) yes, so production and the
 * physical-device test path exercise the tiers for real. But Android's
 * shell domain can't create a sock_file under shell_data_file, so the
 * emulator device suite (adb shell, /data/local/tmp) gets EACCES on any
 * successful bind — the same SELinux limitation that makes the
 * FIFO/mknod checks host-only. Probe once and skip rather than fail. */
static int socket_files_creatable(void)
{
	char dir[512];
	snprintf(dir, sizeof dir, "%s/tawcroot-sockprobe-%d",
		 TAWCROOT_TEST_TMPDIR, getpid());
	mkdir(dir, 0755);
	char sp[600];
	snprintf(sp, sizeof sp, "%s/s", dir);

	int fd = socket(AF_UNIX, SOCK_STREAM, 0);
	struct sockaddr_un sa;
	mk_sockaddr(&sa, sp);
	int ok = fd >= 0 && bind(fd, (struct sockaddr *)&sa, sizeof sa) == 0;
	if (fd >= 0) close(fd);
	unlink(sp);
	rmdir(dir);
	return ok;
}

/* bind through the handler; returns the raw handler rv. th_sys()
 * captures `test_ctx`, so helpers take it explicitly. */
static long th_bind(TestCtx *test_ctx, int fd, const char *guest_path)
{
	struct sockaddr_un sa;
	mk_sockaddr(&sa, guest_path);
	return th_sys(TAWC_SYS_bind, fd, &sa, sizeof sa, 0, 0, 0);
}

/* getsockname through the handler into `out` (must hold 108+). */
static long th_getsockname(TestCtx *test_ctx, int fd,
			   char *out, size_t out_cap)
{
	struct sockaddr_un sa;
	unsigned int len = sizeof sa;
	memset(&sa, 0, sizeof sa);
	long rv = th_sys(TAWC_SYS_getsockname, fd, &sa, &len, 0, 0, 0);
	if (rv < 0) return rv;
	size_t n = strnlen(sa.sun_path, sizeof sa.sun_path);
	if (n + 1 > out_cap) n = out_cap - 1;
	memcpy(out, sa.sun_path, n);
	out[n] = '\0';
	return rv;
}

/* Tier 2: guest suffix short enough for /proc/self/fd/<rootfs_fd>/
 * <suffix> but the host-absolute path overflows sun_path. The bind
 * must succeed, create the socket inode at the translated host
 * location, and getsockname must reverse-translate the /proc spelling
 * back to the guest path. */
socket_test(hosted_unix_bind_over_budget_short_suffix)
{
	th_view v;
	th_setup(&v, "sock-t2");
	test_true(strlen(v.root) > 20);

	char guest[128] = "/run/";
	fill_name(guest + 5, 'a', 82);          /* guest len 87 */
	char host[4300];
	snprintf(host, sizeof host, "%s%s", v.root, guest);
	test_true(strlen(host) > 107);           /* tier 1 must overflow */

	int fd = socket(AF_UNIX, SOCK_STREAM, 0);
	test_true(fd >= 0);
	test_int_eq(th_bind(test_ctx, fd, guest), 0);

	struct stat st = {0};
	test_int_eq(stat(host, &st), 0);
	test_true(S_ISSOCK(st.st_mode));

	char back[128];
	test_int_eq(th_getsockname(test_ctx, fd, back, sizeof back), 0);
	test_str_eq(back, guest);

	test_int_eq(close(fd), 0);
	th_teardown(&v);
}

/* Tier 3: the suffix itself overflows the tier-2 spelling; bind
 * anchors a reserved parent-dir fd. Two binds in the same directory
 * must share one reserved fd (dedup by dev/ino), and getsockname of
 * both must reverse-translate. */
socket_test(hosted_unix_bind_over_budget_deep_suffix)
{
	th_view v;
	th_setup(&v, "sock-t3");

	char dir[64];
	fill_name(dir, 'b', 60);
	char hostdir[4300];
	snprintf(hostdir, sizeof hostdir, "%s/run/%s", v.root, dir);
	test_true(rh_mkdir_p(hostdir, 0755));

	char guest1[128], guest2[128];
	snprintf(guest1, sizeof guest1, "/run/%s/", dir);
	fill_name(guest1 + strlen(guest1), 'c', 40);   /* len 106 */
	snprintf(guest2, sizeof guest2, "/run/%s/", dir);
	fill_name(guest2 + strlen(guest2), 'd', 40);

	size_t reserved_before = tawcroot_n_reserved_fds;

	int fd1 = socket(AF_UNIX, SOCK_STREAM, 0);
	int fd2 = socket(AF_UNIX, SOCK_STREAM, 0);
	test_true(fd1 >= 0 && fd2 >= 0);
	test_int_eq(th_bind(test_ctx, fd1, guest1), 0);
	test_int_eq(th_bind(test_ctx, fd2, guest2), 0);

	/* One parent dir → one reserved anchor for both sockets. */
	test_int_eq((long)(tawcroot_n_reserved_fds - reserved_before), 1);

	char host[4300];
	snprintf(host, sizeof host, "%s%s", v.root, guest1);
	struct stat st = {0};
	test_int_eq(stat(host, &st), 0);
	test_true(S_ISSOCK(st.st_mode));

	char back[128];
	test_int_eq(th_getsockname(test_ctx, fd1, back, sizeof back), 0);
	test_str_eq(back, guest1);
	test_int_eq(th_getsockname(test_ctx, fd2, back, sizeof back), 0);
	test_str_eq(back, guest2);

	test_int_eq(close(fd1), 0);
	test_int_eq(close(fd2), 0);
	th_teardown(&v);
}

/* connect to an over-budget path: the parent fd is transient (no
 * reserved-fd growth), and getpeername on the client reverse-
 * translates the server's stored tier-3 bind spelling. */
socket_test(hosted_unix_connect_over_budget_transient_fd)
{
	th_view v;
	th_setup(&v, "sock-conn");

	char dir[64];
	fill_name(dir, 'b', 60);
	char hostdir[4300];
	snprintf(hostdir, sizeof hostdir, "%s/run/%s", v.root, dir);
	test_true(rh_mkdir_p(hostdir, 0755));

	char guest[128];
	snprintf(guest, sizeof guest, "/run/%s/", dir);
	fill_name(guest + strlen(guest), 'c', 40);

	int srv = socket(AF_UNIX, SOCK_STREAM, 0);
	test_true(srv >= 0);
	test_int_eq(th_bind(test_ctx, srv, guest), 0);       /* reserves the anchor */
	test_int_eq(listen(srv, 1), 0);

	size_t reserved_after_bind = tawcroot_n_reserved_fds;

	int cli = socket(AF_UNIX, SOCK_STREAM, 0);
	test_true(cli >= 0);
	struct sockaddr_un sa;
	mk_sockaddr(&sa, guest);
	test_int_eq(th_sys(TAWC_SYS_connect, cli, &sa, sizeof sa, 0, 0, 0), 0);

	/* connect must not accumulate reserved fds. */
	test_int_eq((long)(tawcroot_n_reserved_fds - reserved_after_bind), 0);

	struct sockaddr_un peer;
	unsigned int plen = sizeof peer;
	memset(&peer, 0, sizeof peer);
	test_int_eq(th_sys(TAWC_SYS_getpeername, cli, &peer, &plen, 0, 0, 0), 0);
	test_str_eq(peer.sun_path, guest);

	test_int_eq(close(cli), 0);
	test_int_eq(close(srv), 0);
	th_teardown(&v);
}

/* A single-component leaf too long for even the tier-3 spelling stays
 * -ENAMETOOLONG (the kernel could not bind a path with that leaf under
 * any prefix longer than ~20 bytes either). */
test(hosted_unix_bind_leaf_too_long_enametoolong)
{
	th_view v;
	th_setup(&v, "sock-long");

	char guest[128] = "/";
	fill_name(guest + 1, 'e', 105);          /* 105-byte leaf at / */

	int fd = socket(AF_UNIX, SOCK_STREAM, 0);
	test_true(fd >= 0);
	test_int_eq(th_bind(test_ctx, fd, guest), TAWC_ENAMETOOLONG);

	test_int_eq(close(fd), 0);
	th_teardown(&v);
}

/* ----- SO_PEERCRED virtualization ---------------------------------- */

/* Local ucred mirror; <sys/socket.h>'s struct ucred needs _GNU_SOURCE. */
struct test_ucred {
	int32_t  pid;
	uint32_t uid;
	uint32_t gid;
};

/* A peer with our own real uid is a guest process and must be reported
 * as virtual root (issue: tmux-so-peercred-real-uid-breaks-peer-cred-
 * check). socketpair peers carry the creating process's creds, so this
 * runs everywhere — no socket file, no SELinux gating. */
test(hosted_so_peercred_reports_virtual_root)
{
	th_view v;
	th_setup(&v, "sock-cred");

	int sv[2];
	test_int_eq(socketpair(AF_UNIX, SOCK_STREAM, 0, sv), 0);

	struct test_ucred cred;
	memset(&cred, 0xff, sizeof cred);
	unsigned int len = sizeof cred;
	test_int_eq(th_sys(TAWC_SYS_getsockopt, sv[0], SOL_SOCKET,
			   SO_PEERCRED, &cred, &len, 0), 0);
	test_int_eq(len, sizeof cred);
	test_int_eq(cred.uid, 0);
	test_int_eq(cred.gid, 0);
	test_int_eq(cred.pid, getpid());  /* pid stays real */

	/* Oversized cap clamps to sizeof ucred like the kernel. */
	unsigned int big = 64;
	test_int_eq(th_sys(TAWC_SYS_getsockopt, sv[0], SOL_SOCKET,
			   SO_PEERCRED, &cred, &big, 0), 0);
	test_int_eq(big, sizeof cred);
	test_int_eq(cred.uid, 0);

	/* Truncated cap: kernel copies just that many bytes and reports
	 * the truncated length; uid (bytes 4..8) still rewritten. */
	memset(&cred, 0xff, sizeof cred);
	unsigned int trunc = 8;
	test_int_eq(th_sys(TAWC_SYS_getsockopt, sv[0], SOL_SOCKET,
			   SO_PEERCRED, &cred, &trunc, 0), 0);
	test_int_eq(trunc, 8);
	test_int_eq(cred.uid, 0);
	test_int_eq(cred.gid, 0xffffffff);  /* beyond len: untouched */

	/* Negative optlen is EINVAL before any kernel call. */
	unsigned int neg = 0xffffffffu;
	test_int_eq(th_sys(TAWC_SYS_getsockopt, sv[0], SOL_SOCKET,
			   SO_PEERCRED, &cred, &neg, 0), TAWC_EINVAL);

	/* Non-PEERCRED options forward untouched. */
	int type = -1;
	unsigned int tlen = sizeof type;
	test_int_eq(th_sys(TAWC_SYS_getsockopt, sv[0], SOL_SOCKET,
			   SO_TYPE, &type, &tlen, 0), 0);
	test_int_eq(type, SOCK_STREAM);

	test_int_eq(close(sv[0]), 0);
	test_int_eq(close(sv[1]), 0);
	th_teardown(&v);
}

/* ----- SCM_CREDENTIALS on send ------------------------------------- */

/* libpulse and GDBus send SCM_CREDENTIALS filled from the virtual ids
 * (uid/gid 0); the kernel refuses ids that aren't the sender's with
 * EPERM, and the handler retries with the real ones. Root may send any
 * ids, so only a non-root run exercises the retry. */
static long send_creds(TestCtx *test_ctx, int fd, uint32_t uid,
		       uint32_t gid, size_t extra)
{
	char byte = 'x';
	struct iovec iov = { &byte, 1 };
	union {
		struct cmsghdr hdr;
		char buf[CMSG_SPACE(sizeof(struct test_ucred)) + 256];
	} ctl;
	memset(&ctl, 0, sizeof ctl);
	struct msghdr mh = {
		.msg_iov = &iov, .msg_iovlen = 1,
		.msg_control = &ctl,
		.msg_controllen = CMSG_SPACE(sizeof(struct test_ucred)) + extra,
	};
	struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
	c->cmsg_level = SOL_SOCKET;
	c->cmsg_type = SCM_CREDENTIALS;
	c->cmsg_len = CMSG_LEN(sizeof(struct test_ucred));
	struct test_ucred cred = { getpid(), uid, gid };
	memcpy(CMSG_DATA(c), &cred, sizeof cred);
	/* `extra` zero bytes only grow msg_controllen: the kernel refuses
	 * the creds block before it reaches them. */
	return th_sys(TAWC_SYS_sendmsg, fd, &mh, MSG_NOSIGNAL, 0, 0, 0);
}

static void recv_creds(TestCtx *test_ctx, int fd, struct test_ucred *out)
{
	char byte;
	struct iovec iov = { &byte, 1 };
	union {
		struct cmsghdr hdr;
		char buf[CMSG_SPACE(sizeof(struct test_ucred))];
	} ctl;
	struct msghdr mh = {
		.msg_iov = &iov, .msg_iovlen = 1,
		.msg_control = &ctl, .msg_controllen = sizeof ctl,
	};
	test_int_eq(recvmsg(fd, &mh, 0), 1);
	struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
	test_true(c != NULL);
	test_int_eq(c->cmsg_type, SCM_CREDENTIALS);
	memcpy(out, CMSG_DATA(c), sizeof *out);
}

test(hosted_sendmsg_scm_credentials_virtual_ids)
{
	th_view v;
	th_setup(&v, "sock-scmcred");

	int sv[2];
	test_int_eq(socketpair(AF_UNIX, SOCK_STREAM, 0, sv), 0);
	int on = 1;
	test_int_eq(setsockopt(sv[1], SOL_SOCKET, SO_PASSCRED, &on, sizeof on), 0);

	/* What libpulse sends from getuid()/getgid() under tawcroot. */
	test_int_eq(send_creds(test_ctx, sv[0], 0, 0, 0), 1);
	struct test_ucred got;
	recv_creds(test_ctx, sv[1], &got);
	test_int_eq(got.pid, getpid());
	test_int_eq(got.uid, getuid());  /* 0 when the run is root */
	test_int_eq(got.gid, getgid());

	/* A control buffer too big to copy keeps the kernel's answer. */
	if (getuid() != 0)
		test_int_eq(send_creds(test_ctx, sv[0], 0, 0, 200), TAWC_EPERM);

	test_int_eq(close(sv[0]), 0);
	test_int_eq(close(sv[1]), 0);
	th_teardown(&v);
}

/* ----- uevent monitor socket --------------------------------------- */

/* libudev's device_monitor_new_full() sequence must complete, or every
 * udev consumer dies — for SDL that means SDL_INIT_HAPTIC fails and
 * SDL3's atomic SDL_Init tears video down with it, so games report
 * "Video subsystem has not been initialized" (issue:
 * sdl-haptic-udev-netlink-kills-video-init).
 *
 * The sequence is: socket(AF_NETLINK, …, NETLINK_KOBJECT_UEVENT),
 * setsockopt(SO_PASSCRED), bind(sockaddr_nl), getsockname() for the
 * assigned port id — with only the socket() and getsockname() results
 * checked by callers, and monitor creation fatal if either fails.
 *
 * Asserting the observable contract rather than the mechanism keeps
 * this valid wherever it runs: the host (and `--device`, which runs as
 * the adb shell uid) may well get a real netlink socket from the
 * kernel, in which case this pins that the handler did not break it.
 * The stub itself is only reachable where the kernel refuses, i.e. the
 * app uid — covered by `test_prodenv_uevent_socket_stub` in the TAWC
 * integration suite, which runs production tawcroot in the
 * untrusted_app domain. */
test(hosted_uevent_monitor_sequence_completes)
{
	th_view v;
	th_setup(&v, "uevent");

	long fd = th_sys(TAWC_SYS_socket, AF_NETLINK,
			 SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK,
			 NETLINK_KOBJECT_UEVENT, 0, 0, 0);
	test_true(fd >= 0);

	/* Native on both a netlink socket and the AF_UNIX stub; untrapped,
	 * so it goes straight to the kernel either way. */
	int one = 1;
	test_int_eq(setsockopt((int)fd, SOL_SOCKET, SO_PASSCRED,
			       &one, sizeof one), 0);

	struct sockaddr_nl snl;
	memset(&snl, 0, sizeof snl);
	snl.nl_family = AF_NETLINK;
	snl.nl_groups = 0;  /* no multicast: needs no CAP_NET_ADMIN */
	test_int_eq(th_sys(TAWC_SYS_bind, fd, &snl, sizeof snl, 0, 0, 0), 0);

	/* monitor_set_nl_address() reads nl_pid back out of this. */
	struct sockaddr_nl got;
	memset(&got, 0xff, sizeof got);
	unsigned int len = sizeof got;
	test_int_eq(th_sys(TAWC_SYS_getsockname, fd, &got, &len, 0, 0, 0), 0);
	test_int_eq(len, sizeof got);
	test_int_eq(got.nl_family, AF_NETLINK);
	test_int_eq(got.nl_groups, 0);

	/* Subscribed to nothing, so a read never has anything for us. */
	char buf[64];
	test_int_eq((int)recv((int)fd, buf, sizeof buf, MSG_DONTWAIT), -1);
	test_int_eq(errno, EAGAIN);

	test_int_eq(close((int)fd), 0);
	th_teardown(&v);
}

/* Register the successful-bind tests only where a socket file can
 * actually be created in the test tmpdir (host, and app context on a
 * real device). See socket_files_creatable() above. The
 * enametoolong test never reaches a kernel bind, so it registers
 * unconditionally via test() and runs everywhere. */
register_dynamic_tests
{
	if (!socket_files_creatable()) return;
	csview mod = test_module_from_file(__FILE__);
	register_test(mod, c_sv("hosted_unix_bind_over_budget_short_suffix"),
		      test_hosted_unix_bind_over_budget_short_suffix,
		      nullptr, nullptr);
	register_test(mod, c_sv("hosted_unix_bind_over_budget_deep_suffix"),
		      test_hosted_unix_bind_over_budget_deep_suffix,
		      nullptr, nullptr);
	register_test(mod, c_sv("hosted_unix_connect_over_budget_transient_fd"),
		      test_hosted_unix_connect_over_budget_transient_fd,
		      nullptr, nullptr);
}


/* An AF_UNIX address longer than sockaddr_un is EINVAL, as natively;
 * it used to be clamped and translated. */
test(hosted_unix_addr_too_long_is_einval)
{
	th_view v;
	th_setup(&v, "sock-toolong");
	char buf[128] = { 0 };
	struct sockaddr_un *sa = (struct sockaddr_un *)buf;
	sa->sun_family = AF_UNIX;
	strcpy(sa->sun_path, "/run/x.sock");
	int fd = socket(AF_UNIX, SOCK_DGRAM, 0);
	test_int_eq(th_sys(TAWC_SYS_connect, fd, buf, 112, 0, 0, 0), -EINVAL);
	test_int_eq(th_sys(TAWC_SYS_sendto, fd, "x", 1, 0, buf, 128), -EINVAL);
	test_int_eq(th_sys(TAWC_SYS_bind, fd, buf, 111, 0, 0, 0), -EINVAL);
	close(fd);
	th_teardown(&v);
}

/* The kernel takes addrlen as an int: junk in the register's high half
 * is ignored, so the address is still translated (here: no such
 * socket in the view, ENOENT). */
test(hosted_unix_addrlen_high_bits_ignored)
{
	th_view v;
	th_setup(&v, "sock-hibits");
	struct sockaddr_un sa;
	mk_sockaddr(&sa, "/no-such.sock");
	long len = (long)(offsetof(struct sockaddr_un, sun_path) +
			  sizeof "/no-such.sock") | (1L << 32);
	int fd = socket(AF_UNIX, SOCK_DGRAM, 0);
	test_int_eq(th_sys(TAWC_SYS_connect, fd, &sa, len, 0, 0, 0), -ENOENT);
	test_int_eq(th_sys(TAWC_SYS_sendto, fd, "x", 1, 0, &sa, len), -ENOENT);
	close(fd);
	th_teardown(&v);
}

/* Name the view like an app install, so that its net policy is read. */
static void view_is_distro(void)
{
	size_t n = tawcroot_rootfs_host_path_len;
	snprintf(tawcroot_rootfs_host_path + n,
		 sizeof tawcroot_rootfs_host_path - n, "/distros/t/rootfs");
	tawcroot_rootfs_host_path_len = strlen(tawcroot_rootfs_host_path);
}

static int g_sends;

/* No packet leaves the test: a send that gets this far is counted. */
static bool swallow_sends_hook(long nr, const long args[6], long *ret)
{
	(void)args;
	if (nr != TAWC_SYS_sendto && nr != TAWC_SYS_sendmsg &&
	    nr != TAWC_SYS_sendmmsg && nr != TAWC_SYS_connect)
		return false;
	g_sends++;
	*ret = 1;
	return true;
}

/* A destination the net policy refuses reaches the kernel by none of the
 * calls that take one. */
test(hosted_net_policy_covers_every_send)
{
	th_view v;
	th_setup(&v, "sock-policy");
	char p[4400];
	snprintf(p, sizeof p, "%s/distros/t", v.root);
	test_true(rh_mkdir_p(p, 0755));
	snprintf(p, sizeof p, "%s/distros/t/netpolicy", v.root);
	test_true(rh_write_text(p, "tun 0 0\ndeny 192.0.2.0/24\n"));
	view_is_distro();

	struct sockaddr_in no = { .sin_family = AF_INET, .sin_port = 9 };
	struct sockaddr_in yes = no;
	no.sin_addr.s_addr = __builtin_bswap32(0xc0000207);    /* 192.0.2.7 */
	yes.sin_addr.s_addr = __builtin_bswap32(0xc6336401);   /* 198.51.100.1 */
	struct sockaddr_in6 no6 = { .sin6_family = AF_INET6, .sin6_port = 9 };
	no6.sin6_addr.s6_addr[10] = no6.sin6_addr.s6_addr[11] = 0xff;
	memcpy(no6.sin6_addr.s6_addr + 12, &no.sin_addr, 4);
	/* As callers pass it: a storage larger than the address. */
	struct sockaddr_storage big = { 0 };
	memcpy(&big, &no, sizeof no);
	struct ucred cr = { getpid(), 0, 0 };
	union { char b[CMSG_SPACE(sizeof cr)]; struct cmsghdr h; } ctl = {
		.h = { .cmsg_len = CMSG_LEN(sizeof cr), .cmsg_level = SOL_SOCKET,
		       .cmsg_type = SCM_CREDENTIALS },
	};
	memcpy(CMSG_DATA(&ctl.h), &cr, sizeof cr);

	const struct { void *sa; socklen_t len; long want; } T[] = {
		{ &no, sizeof no, -ENETUNREACH },
		{ &no6, sizeof no6, -ENETUNREACH },
		{ &big, sizeof big, -ENETUNREACH },
		{ &yes, sizeof yes, 1 },
	};
	char byte[] = "x";
	struct iovec iov = { byte, 1 };
	int fd = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK, 0);
	int waits = socket(AF_INET, SOCK_DGRAM, 0);
	test_true(fd >= 0 && waits >= 0);
	tawcroot_test_raw_hook = swallow_sends_hook;
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++)
	for (int c = 0; c < 6; c++) {
		int s = c % 2 || T[i].want == 1 ? fd : waits;
		struct msghdr mh = { .msg_name = T[i].sa, .msg_namelen = T[i].len,
				     .msg_iov = &iov, .msg_iovlen = 1 };
		struct mmsghdr mm[2] = { { .msg_hdr = mh }, { .msg_hdr = mh } };
		g_sends = 0;
		long rv = 0;
		switch (c) {
		case 0:
		case 1: rv = th_sys(TAWC_SYS_sendto, s, "x", 1, 0, T[i].sa,
				    T[i].len); break;
		case 2: mh.msg_control = &ctl;
			mh.msg_controllen = sizeof ctl;
			/* fallthrough */
		case 3: rv = th_sys(TAWC_SYS_sendmsg, s, &mh, 0, 0, 0, 0); break;
		case 4: mm[0].msg_hdr.msg_name = &yes;
			mm[0].msg_hdr.msg_namelen = sizeof yes;
			rv = th_sys(TAWC_SYS_sendmmsg, s, mm, 2, 0, 0, 0); break;
		case 5: rv = th_sys(TAWC_SYS_connect, s, T[i].sa, T[i].len, 0,
				    0, 0); break;
		}
		if (rv != T[i].want) printf("    row %zu call %d\n", i, c);
		test_int_eq(rv, T[i].want);
		test_int_eq(g_sends, (T[i].want == 1));
	}
	/* An address that can't be read is no way round it either. */
	struct msghdr mh = { .msg_name = (void *)0x1000L, .msg_namelen = 16,
			     .msg_iov = &iov, .msg_iovlen = 1 };
	g_sends = 0;
	test_int_eq(th_sys(TAWC_SYS_sendto, fd, "x", 1, 0, 0x1000L, 16), -EFAULT);
	test_int_eq(th_sys(TAWC_SYS_connect, fd, 0x1000L, 16, 0, 0, 0), -EFAULT);
	test_int_eq(th_sys(TAWC_SYS_sendmsg, fd, &mh, 0, 0, 0, 0), -EFAULT);
	test_int_eq(th_sys(TAWC_SYS_sendmsg, fd, 0x1000L, 0, 0, 0, 0), -EFAULT);
	test_int_eq(g_sends, 0);
	tawcroot_test_raw_hook = NULL;
	close(fd);
	close(waits);
	th_teardown(&v);
}

static int  g_bind_opt;    /* the option this kernel knows */
static long g_bind_err;

/* A kernel that doesn't let an app bind a socket to an interface. */
static bool no_bind_hook(long nr, const long args[6], long *ret)
{
	int dev = args[1] == SOL_SOCKET && (args[2] == SO_BINDTODEVICE ||
					    args[2] == 62 /* BINDTOIFINDEX */);
	if (nr == TAWC_SYS_getsockopt && dev && args[2] == 62 &&
	    g_bind_opt != 62) {
		*ret = -ENOPROTOOPT;
		return true;
	}
	if (nr == TAWC_SYS_setsockopt && dev) {
		*ret = args[2] == g_bind_opt ? g_bind_err : -ENOPROTOOPT;
		return true;
	}
	return swallow_sends_hook(nr, args, ret);
}

/* There a route-all distro's sockets are kept to routes without a gateway
 * and to the interface; with the interface gone, or for any other
 * refusal, nothing is sent. */
test(hosted_net_policy_kernel_wont_bind)
{
	th_view v;
	th_setup(&v, "sock-nobind");
	char dir[4400], p[4500];
	snprintf(dir, sizeof dir, "%s/distros/t", v.root);
	test_true(rh_mkdir_p(dir, 0755));
	snprintf(p, sizeof p, "%s/netpolicy", dir);
	view_is_distro();

	struct sockaddr_in to = { .sin_family = AF_INET, .sin_port = 9 };
	to.sin_addr.s_addr = __builtin_bswap32(0xc0000207);    /* 192.0.2.7 */
	struct sockaddr_in6 to6 = { .sin6_family = AF_INET6, .sin6_port = 9 };
	to6.sin6_addr.s6_addr[10] = to6.sin6_addr.s6_addr[11] = 0xff;
	memcpy(to6.sin6_addr.s6_addr + 12, &to.sin_addr, 4);

	const struct { int opt; long err; int tun; int ok; } T[] = {
		{ 62, -EPERM, 1, 1 },                /* 1: loopback, always there */
		{ 62, -EACCES, 1, 1 },
		{ SO_BINDTODEVICE, -EPERM, 1, 1 },
		{ 62, -EPERM, 0x7ffffff0, 0 },
		{ 62, -ENODEV, 1, 0 },
		{ SO_BINDTODEVICE, -ENODEV, 1, 0 },
	};
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++)
	for (int k = 0; k < 4; k++) {
		int v6 = k & 1, type = k & 2 ? SOCK_STREAM : SOCK_DGRAM;
		char text[80];
		snprintf(text, sizeof text, "tun %d 1\nroute 127.0.0.1\nhide\n",
			 T[i].tun);
		test_true(rh_write_text(p, text));
		g_bind_opt = T[i].opt;
		g_bind_err = T[i].err;
		g_sends = 0;
		int fd = socket(v6 ? AF_INET6 : AF_INET, type | SOCK_NONBLOCK, 0);
		test_true(fd >= 0);
		tawcroot_test_raw_hook = no_bind_hook;
		for (int again = 0; again < 2; again++)
			test_int_eq(th_sys(TAWC_SYS_connect, fd,
					   v6 ? (void *)&to6 : (void *)&to,
					   v6 ? sizeof to6 : sizeof to, 0, 0, 0),
				    (T[i].ok ? 1 : -ENETUNREACH));
		tawcroot_test_raw_hook = NULL;
		test_int_eq(g_sends, (T[i].ok ? 2 : 0));
		int on = 0, idx = 0;
		socklen_t len = sizeof on;
		test_int_eq(getsockopt(fd, SOL_SOCKET, SO_DONTROUTE, &on, &len), 0);
		len = sizeof idx;
		test_int_eq(getsockopt(fd, IPPROTO_IP, 50 /* IP_UNICAST_IF */,
				       &idx, &len), 0);
		if (T[i].ok) {
			test_true(on != 0);
			test_int_eq((int)__builtin_bswap32((uint32_t)idx), 1);
		} else {
			test_int_eq(idx, 0);
		}
		close(fd);
	}
	th_teardown(&v);
}
