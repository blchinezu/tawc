/* Per-distro network policy for TAWC's ZeroTier networks. Format and
 * semantics in include/net_policy.h; the why in notes/zerotier.md.
 *
 * Route-all distros: every inet socket is bound to the tunnel interface
 * (SO_BINDTOIFINDEX), so once the tunnel goes down or away the kernel
 * refuses to send it anywhere else, whatever Android's routing rules do
 * meanwhile. Where the kernel doesn't let an app bind: direct_only().
 * Connect and addressed sends refuse when the socket isn't bound to the
 * current tunnel, and bind the source address of the right network.
 * Other distros: addresses of TAWC networks they aren't linked
 * to are refused, and while the tunnel carries a default route their
 * other connections are protected from the VPN through netd's fwmarkd,
 * as VpnService.protect does (distro processes share the VPN owner's
 * uid, which netd lets protect).
 *
 * Handler-reachable: no libc, frames under 1 KiB, the policy text and
 * its path live in a path scratch slot. Each call reads the file fresh;
 * an absent file costs one failed openat. */

#include <stddef.h>
#include <stdint.h>

#include "errno_neg.h"
#include "net_policy.h"
#include "path.h"
#include "path_scratch.h"
#include "raw_sys.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"
#include "usercopy.h"

#define AF_UNIX_F   1
#define AF_INET_F   2
#define AF_INET6_F  10
#define SOCK_STREAM_F 1
#define SOL_SOCKET_F 1
#define SOL_IP_F 0
#define SO_DONTROUTE_F 5
#define SO_BINDTODEVICE_F 25
#define SO_MARK_F   36
#define SO_BINDTOIFINDEX_F 62
#define IP_UNICAST_IF_F 50
#define SCM_RIGHTS_F 1
#define SIOCGIFNAME_F 0x8910
#define ENOPROTOOPT_NEG (-92)
#define EBADMSG_NEG (-74)

/* netd's Fwmark: netId:16, explicitlySelected:1, protectedFromVpn:1. */
#define FWMARK_PROTECTED 0x20000u
/* FwmarkCommand::PROTECT_FROM_VPN */
#define FWMARK_CMD_PROTECT 3

/* --- text parsing --------------------------------------------------- */

struct cursor {
	const char *p, *end;
};

static int is_space(char c) { return c == ' ' || c == '\t' || c == '\r'; }

/* Next token on the current line; 0 at end of line (cursor stays on the
 * newline). */
static size_t token(struct cursor *c, const char **tok)
{
	while (c->p < c->end && is_space(*c->p)) c->p++;
	const char *s = c->p;
	while (c->p < c->end && !is_space(*c->p) && *c->p != '\n') c->p++;
	*tok = s;
	return (size_t)(c->p - s);
}

static void next_line(struct cursor *c)
{
	while (c->p < c->end && *c->p != '\n') c->p++;
	if (c->p < c->end) c->p++;
}

static int tok_is(const char *t, size_t n, const char *word)
{
	size_t i = 0;
	for (; i < n; i++)
		if (word[i] != t[i]) return 0;
	return word[i] == 0;
}

static int parse_uint(const char *t, size_t n, uint32_t max, uint32_t *out)
{
	if (n == 0 || n > 10) return 0;
	uint64_t v = 0;
	for (size_t i = 0; i < n; i++) {
		if (t[i] < '0' || t[i] > '9') return 0;
		v = v * 10 + (uint64_t)(t[i] - '0');
	}
	if (v > max) return 0;
	*out = (uint32_t)v;
	return 1;
}

/* "a.b.c.d" (host order out). */
static int parse_ip4(const char *t, size_t n, uint32_t *out)
{
	uint32_t v = 0;
	size_t start = 0;
	int parts = 0;
	for (size_t i = 0; i <= n; i++) {
		if (i == n || t[i] == '.') {
			uint32_t b;
			if (!parse_uint(t + start, i - start, 255, &b)) return 0;
			v = (v << 8) | b;
			parts++;
			start = i + 1;
		}
	}
	if (parts != 4) return 0;
	*out = v;
	return 1;
}

/* "a.b.c.d/bits". */
static int parse_cidr4(const char *t, size_t n, uint32_t *addr, uint32_t *bits)
{
	size_t slash = 0;
	while (slash < n && t[slash] != '/') slash++;
	if (slash == n) return 0;
	return parse_ip4(t, slash, addr) &&
	       parse_uint(t + slash + 1, n - slash - 1, 32, bits);
}

static uint32_t mask4(uint32_t bits)
{
	return bits == 0 ? 0 : 0xffffffffu << (32 - bits);
}

void tawc_np_info(const char *text, size_t n, struct tawc_np_info *out)
{
	memset(out, 0, sizeof *out);
	struct cursor c = { text, text + n };
	while (c.p < c.end) {
		const char *t, *a, *b;
		size_t tn = token(&c, &t);
		if (tok_is(t, tn, "tun")) {
			size_t an = token(&c, &a), bn = token(&c, &b);
			uint32_t idx, d;
			if (parse_uint(a, an, 0x7fffffff, &idx) &&
			    parse_uint(b, bn, 1, &d)) {
				out->tun = (int32_t)idx;
				out->dflt = (int)d;
			}
		} else if (tok_is(t, tn, "route")) {
			size_t an = token(&c, &a);
			uint32_t src;
			if (parse_ip4(a, an, &src)) {
				out->route = 1;
				out->route_src = src;
			}
		} else if (tok_is(t, tn, "hide")) {
			out->hide = 1;
		}
		next_line(&c);
	}
}

int tawc_np_classify4(const char *text, size_t n, uint32_t dst,
		      uint32_t *src)
{
	/* Loopback stays loopback. */
	if ((dst >> 24) == 127 || dst == 0) return TAWC_NP_NONE;
	struct tawc_np_info info;
	tawc_np_info(text, n, &info);
	int best = -1;
	int best_deny = 0;
	uint32_t best_src = 0;
	struct cursor c = { text, text + n };
	while (c.p < c.end) {
		const char *t, *a, *b;
		size_t tn = token(&c, &t);
		int allow = tok_is(t, tn, "allow");
		if (allow || tok_is(t, tn, "deny")) {
			size_t an = token(&c, &a);
			uint32_t net, bits, s = 0;
			int ok = parse_cidr4(a, an, &net, &bits);
			if (ok && allow) {
				size_t bn = token(&c, &b);
				ok = parse_ip4(b, bn, &s);
			}
			if (ok && ((net ^ dst) & mask4(bits)) == 0 &&
			    (int)bits > best) {
				best = (int)bits;
				best_deny = !allow;
				best_src = s;
			}
		}
		next_line(&c);
	}
	if (best >= 0 && best_deny) return TAWC_NP_REFUSE;
	if (best >= 0) {
		*src = best_src;
		return TAWC_NP_TUNNEL;
	}
	if (info.route) {
		*src = info.route_src;
		return TAWC_NP_TUNNEL;
	}
	return info.tun > 0 && info.dflt ? TAWC_NP_PROTECT : TAWC_NP_NONE;
}

int tawc_np_classify6(const char *text, size_t n, const uint8_t *dst)
{
	static const uint8_t loopback[16] = { [15] = 1 };
	static const uint8_t any[16];
	if (memcmp(dst, loopback, 16) == 0 || memcmp(dst, any, 16) == 0)
		return TAWC_NP_NONE;
	struct tawc_np_info info;
	tawc_np_info(text, n, &info);
	/* The bridge carries IPv4 only: a route-all distro has no IPv6. */
	if (info.route) return TAWC_NP_REFUSE;
	return info.tun > 0 && info.dflt ? TAWC_NP_PROTECT : TAWC_NP_NONE;
}

int tawc_np_shown4(const char *text, size_t n, uint32_t addr)
{
	struct cursor c = { text, text + n };
	while (c.p < c.end) {
		const char *t, *a;
		size_t tn = token(&c, &t);
		if (tok_is(t, tn, "show")) {
			size_t an = token(&c, &a);
			uint32_t v;
			if (parse_ip4(a, an, &v) && v == addr) return 1;
		}
		next_line(&c);
	}
	return 0;
}

/* --- loading -------------------------------------------------------- */

int tawcroot_policy_direct;

/* `<prefix>/distros/<id>/netpolicy[-direct]` from the rootfs host path
 * `<prefix>/distros/<id>/rootfs[/...]`. 0 when the path isn't shaped
 * like an app install (host tests, `-r /`). */
static int policy_path(char *out, size_t cap)
{
	const char *root = tawcroot_rootfs_host_path;
	size_t n = tawcroot_rootfs_host_path_len;
	static const char key[] = "/distros/";
	const size_t kn = sizeof key - 1;
	for (size_t i = 0; i + kn < n; i++) {
		if (memcmp(root + i, key, kn) != 0) continue;
		size_t id = i + kn, j = id;
		while (j < n && root[j] != '/') j++;
		static const char rf[] = "/rootfs";
		const size_t rn = sizeof rf - 1;
		if (j == id || j + rn > n || memcmp(root + j, rf, rn) != 0 ||
		    (j + rn < n && root[j + rn] != '/'))
			continue;
		static const char leaf[] = "/netpolicy-direct";
		const size_t ln = sizeof leaf - 1 -
			(tawcroot_policy_direct ? 0 : sizeof "-direct" - 1);
		if (j + sizeof leaf > cap) return 0;
		memcpy(out, root, j);
		memcpy(out + j, leaf, ln);
		out[j + ln] = 0;
		return 1;
	}
	return 0;
}

/* The policy text into `buf`; its length, 0 when there is none. */
static size_t load(struct tawcroot_path_scratch *s)
{
	char *path = s->buf[0];
	char *buf = s->buf[1];
	if (!policy_path(path, TAWCROOT_PATH_SCRATCH_SIZE)) return 0;
	long fd = tawc_openat(AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
	if (fd < 0) return 0;
	size_t n = 0;
	while (n < TAWCROOT_PATH_SCRATCH_SIZE - 1) {
		size_t want = TAWCROOT_PATH_SCRATCH_SIZE - 1 - n;
		long r = tawc_read((int)fd, buf + n, want);
		if (r <= 0) break;
		n += (size_t)r;
		if ((size_t)r < want) break;  /* a file: that was its end */
	}
	tawc_close((int)fd);
	buf[n] = 0;
	return n;
}

/* --- socket helpers ------------------------------------------------- */

struct sa_in {
	uint16_t family;
	uint16_t port;
	uint8_t  addr[4];
	uint8_t  zero[8];
};

struct sa_in6 {
	uint16_t family;
	uint16_t port;
	uint32_t flow;
	uint8_t  addr[16];
	uint32_t scope;
};

static long getopt_int(int fd, int level, int opt, int *out)
{
	uint32_t len = sizeof *out;
	return TAWC_RAW(TAWC_SYS_getsockopt, fd, level, opt, (long)out,
			(long)&len, 0);
}

static long setopt_int(int fd, int level, int opt, int v)
{
	return TAWC_RAW(TAWC_SYS_setsockopt, fd, level, opt, (long)&v,
			sizeof v, 0);
}

static int may_not_bind(long e) { return e == TAWC_EPERM || e == TAWC_EACCES; }

/* For devices that don't let an app bind a socket to an interface: Linux
 * before 5.7 without the backport, and the S23 since Android 17.
 * SO_DONTROUTE keeps the socket
 * to routes without a gateway: the tunnel's default route has none,
 * Wi-Fi's has one. So the VPN's routing rule carries it, and when that is
 * gone no other default route does. IP_UNICAST_IF ties what isn't TCP to
 * the interface, and fails when that no longer exists. Weaker than a
 * bound socket in one case, notes/zerotier.md. */
static int is_direct_only(int fd, int32_t tun)
{
	int idx = 0, on = 0;
	return getopt_int(fd, SOL_IP_F, IP_UNICAST_IF_F, &idx) == 0 &&
	       (uint32_t)idx == __builtin_bswap32((uint32_t)tun) &&
	       getopt_int(fd, SOL_SOCKET_F, SO_DONTROUTE_F, &on) == 0 && on;
}

static long direct_only(int fd, int32_t tun)
{
	if (is_direct_only(fd, tun)) return 0;
	if (setopt_int(fd, SOL_SOCKET_F, SO_DONTROUTE_F, 1) != 0 ||
	    setopt_int(fd, SOL_IP_F, IP_UNICAST_IF_F,
		       (int)__builtin_bswap32((uint32_t)tun)) != 0)
		return TAWC_ENETUNREACH;
	return 0;
}

/* Bound to the tunnel: 0 yes, else a negative errno. Binds a socket
 * that isn't bound to any device yet. EPERM or EACCES: the kernel
 * doesn't let us. */
static long bind_device(int fd, int32_t tun)
{
	int cur = 0;
	long e = getopt_int(fd, SOL_SOCKET_F, SO_BINDTOIFINDEX_F, &cur);
	if (e == 0) {
		if (cur == tun) return 0;
		if (cur != 0) return TAWC_ENETUNREACH;
		e = setopt_int(fd, SOL_SOCKET_F, SO_BINDTOIFINDEX_F, tun);
		return e == 0 || may_not_bind(e) ? e : TAWC_ENETUNREACH;
	}
	if (e != ENOPROTOOPT_NEG) return TAWC_ENETUNREACH;
	/* Pre-5.0 kernels: by name. */
	struct { char name[16]; int32_t index; uint8_t pad[20]; } ifr;
	memset(&ifr, 0, sizeof ifr);
	ifr.index = tun;
	if (TAWC_RAW(TAWC_SYS_ioctl, fd, SIOCGIFNAME_F, (long)&ifr, 0, 0, 0) < 0)
		return TAWC_ENETUNREACH;
	char have[16];
	uint32_t hl = sizeof have;
	memset(have, 0, sizeof have);
	if (TAWC_RAW(TAWC_SYS_getsockopt, fd, SOL_SOCKET_F, SO_BINDTODEVICE_F,
		     (long)have, (long)&hl, 0) == 0 && have[0]) {
		return memcmp(have, ifr.name, sizeof have) == 0 ? 0
							       : TAWC_ENETUNREACH;
	}
	size_t nl = 0;
	while (nl < sizeof ifr.name && ifr.name[nl]) nl++;
	e = TAWC_RAW(TAWC_SYS_setsockopt, fd, SOL_SOCKET_F, SO_BINDTODEVICE_F,
		     (long)ifr.name, (long)nl + 1, 0);
	return e == 0 || may_not_bind(e) ? e : TAWC_ENETUNREACH;
}

/* A route-all distro's socket: in the tunnel or nowhere. 0, else a
 * negative errno. */
static long ensure_tunnel(int fd, int32_t tun)
{
	long e = bind_device(fd, tun);
	return may_not_bind(e) ? direct_only(fd, tun) : e;
}

/* Bind an unbound socket's source to `src` (port 0). A socket the
 * guest already bound keeps its address. */
static void ensure_source(int fd, int family, uint32_t src)
{
	union { struct sa_in in; struct sa_in6 in6; } cur;
	uint32_t len = sizeof cur;
	memset(&cur, 0, sizeof cur);
	if (TAWC_RAW(TAWC_SYS_getsockname, fd, (long)&cur, (long)&len, 0, 0, 0) < 0)
		return;
	if (family == AF_INET_F) {
		static const uint8_t any[4];
		if (cur.in.port != 0 || memcmp(cur.in.addr, any, 4) != 0) return;
		struct sa_in sa;
		memset(&sa, 0, sizeof sa);
		sa.family = AF_INET_F;
		sa.addr[0] = (uint8_t)(src >> 24);
		sa.addr[1] = (uint8_t)(src >> 16);
		sa.addr[2] = (uint8_t)(src >> 8);
		sa.addr[3] = (uint8_t)src;
		(void)TAWC_RAW(TAWC_SYS_bind, fd, (long)&sa, sizeof sa, 0, 0, 0);
	} else {
		static const uint8_t any[16];
		if (cur.in6.port != 0 || memcmp(cur.in6.addr, any, 16) != 0) return;
		struct sa_in6 sa;
		memset(&sa, 0, sizeof sa);
		sa.family = AF_INET6_F;
		sa.addr[10] = 0xff;
		sa.addr[11] = 0xff;
		sa.addr[12] = (uint8_t)(src >> 24);
		sa.addr[13] = (uint8_t)(src >> 16);
		sa.addr[14] = (uint8_t)(src >> 8);
		sa.addr[15] = (uint8_t)src;
		(void)TAWC_RAW(TAWC_SYS_bind, fd, (long)&sa, sizeof sa, 0, 0, 0);
	}
}

struct kmsghdr {
	uint64_t name;
	uint32_t namelen;
	uint32_t pad;
	uint64_t iov;
	uint64_t iovlen;
	uint64_t control;
	uint64_t controllen;
	int32_t  flags;
	uint32_t pad2;
};

/* One FwmarkCommand to netd for `fd`; netd's answer (0 or -errno). */
static long fwmark_send(int fd, uint32_t cmd_len)
{
	long s = TAWC_RAW(TAWC_SYS_socket, AF_UNIX_F, SOCK_STREAM_F | O_CLOEXEC,
			  0, 0, 0, 0);
	if (s < 0) return s;
	static const char path[] = "/dev/socket/fwmarkd";
	struct { uint16_t family; char path[sizeof path]; } un;
	un.family = AF_UNIX_F;
	memcpy(un.path, path, sizeof path);
	long e = TAWC_RAW(TAWC_SYS_connect, s, (long)&un, sizeof un, 0, 0, 0);
	if (e == 0) {
		uint32_t cmd[4] = { FWMARK_CMD_PROTECT, 0, 0, 0 };
		struct { uint64_t base, len; } iov = { (uint64_t)(uintptr_t)cmd, cmd_len };
		struct {
			uint64_t len;
			int32_t  level;
			int32_t  type;
			int32_t  fd;
			int32_t  pad;
		} ctl = { 20, SOL_SOCKET_F, SCM_RIGHTS_F, fd, 0 };
		struct kmsghdr mh;
		memset(&mh, 0, sizeof mh);
		mh.iov = (uint64_t)(uintptr_t)&iov;
		mh.iovlen = 1;
		mh.control = (uint64_t)(uintptr_t)&ctl;
		mh.controllen = sizeof ctl;
		e = TAWC_RAW(TAWC_SYS_sendmsg, s, (long)&mh, 0, 0, 0, 0);
		if (e >= 0) {
			int32_t answer = TAWC_EIO;
			long r = TAWC_RAW(TAWC_SYS_recvfrom, s, (long)&answer,
					  sizeof answer, 0, 0, 0);
			e = r == (long)sizeof answer ? answer : TAWC_EIO;
		}
	}
	tawc_close((int)s);
	return e;
}

/* Around the VPN, like VpnService.protect. Already protected: done. */
static void ensure_protected(int fd)
{
	int mark = 0;
	if (getopt_int(fd, SOL_SOCKET_F, SO_MARK_F, &mark) == 0 &&
	    ((uint32_t)mark & FWMARK_PROTECTED))
		return;
	/* FwmarkCommand is 16 bytes on current Android, 12 before
	 * trafficCtrlInfo; netd rejects any other size with EBADMSG. */
	if (fwmark_send(fd, 16) == EBADMSG_NEG) (void)fwmark_send(fd, 12);
}

/* --- handler glue --------------------------------------------------- */

/* Is `addr` (host order) one of this distro's tunnel addresses? */
static int own_tunnel_addr(const char *text, size_t n, uint32_t addr)
{
	struct cursor c = { text, text + n };
	while (c.p < c.end) {
		const char *t, *a, *b;
		size_t tn = token(&c, &t);
		uint32_t v;
		if (tok_is(t, tn, "route")) {
			size_t an = token(&c, &a);
			if (parse_ip4(a, an, &v) && v == addr) return 1;
		} else if (tok_is(t, tn, "allow")) {
			(void)token(&c, &a);
			size_t bn = token(&c, &b);
			if (parse_ip4(b, bn, &v) && v == addr) return 1;
		}
		next_line(&c);
	}
	return 0;
}

int tawcroot_netpol_accepted(int fd)
{
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	size_t n = load(s);
	if (n == 0) return 0;
	const char *text = s->buf[1];
	struct tawc_np_info info;
	tawc_np_info(text, n, &info);
	if (!info.route) return 0;
	union { struct sa_in in; struct sa_in6 in6; } local;
	uint32_t len = sizeof local;
	memset(&local, 0, sizeof local);
	if (TAWC_RAW(TAWC_SYS_getsockname, fd, (long)&local, (long)&len, 0, 0, 0) < 0)
		return 0;
	uint32_t addr;
	if (local.in.family == AF_INET_F) {
		addr = (uint32_t)local.in.addr[0] << 24 | (uint32_t)local.in.addr[1] << 16 |
		       (uint32_t)local.in.addr[2] << 8 | local.in.addr[3];
	} else if (local.in.family == AF_INET6_F) {
		static const uint8_t loopback[16] = { [15] = 1 };
		static const uint8_t mapped[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };
		if (memcmp(local.in6.addr, loopback, 16) == 0) return 0;
		if (memcmp(local.in6.addr, mapped, 12) != 0) {
			tawc_close(fd);
			return 1;
		}
		addr = (uint32_t)local.in6.addr[12] << 24 | (uint32_t)local.in6.addr[13] << 16 |
		       (uint32_t)local.in6.addr[14] << 8 | local.in6.addr[15];
	} else {
		return 0;
	}
	if ((addr >> 24) == 127 || own_tunnel_addr(text, n, addr)) return 0;
	tawc_close(fd);
	return 1;
}

long tawcroot_netpol_dest(int fd, const void *addr, long len)
{
	if (len < 2) return 0;
	union { struct sa_in in; struct sa_in6 in6; } sa;
	memset(&sa, 0, sizeof sa);
	size_t want = len < (long)sizeof sa ? (size_t)len : sizeof sa;
	memcpy(&sa, addr, want);
	int family = sa.in.family;
	if (family != AF_INET_F && family != AF_INET6_F) return 0;

	int v4 = family == AF_INET_F;
	uint32_t dst = 0;
	if (v4) {
		if (want < 8) return 0;
		dst = (uint32_t)sa.in.addr[0] << 24 | (uint32_t)sa.in.addr[1] << 16 |
		      (uint32_t)sa.in.addr[2] << 8 | sa.in.addr[3];
	} else {
		if (want < 24) return 0;
		static const uint8_t mapped[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };
		if (memcmp(sa.in6.addr, mapped, 12) == 0) {
			v4 = 1;
			dst = (uint32_t)sa.in6.addr[12] << 24 | (uint32_t)sa.in6.addr[13] << 16 |
			      (uint32_t)sa.in6.addr[14] << 8 | sa.in6.addr[15];
		}
	}

	TAWCROOT_PATH_SCRATCH_AUTO(s);
	size_t n = load(s);
	if (n == 0) return 0;
	const char *text = s->buf[1];
	struct tawc_np_info info;
	tawc_np_info(text, n, &info);

	uint32_t src = 0;
	int action = v4 ? tawc_np_classify4(text, n, dst, &src)
			: tawc_np_classify6(text, n, sa.in6.addr);
	switch (action) {
	case TAWC_NP_REFUSE:
		return TAWC_ENETUNREACH;
	case TAWC_NP_PROTECT:
		ensure_protected(fd);
		return 0;
	case TAWC_NP_TUNNEL:
		if (info.route) {
			if (info.tun <= 0) return TAWC_ENETUNREACH;
			long e = ensure_tunnel(fd, info.tun);
			if (e < 0) return e;
		} else if (info.tun > 0) {
			/* A linked network's range. While the tunnel covers every
			 * app it routes only shared networks; bound to the
			 * interface, the kernel takes the destination as on-link
			 * and sends it through anyway. Best effort: otherwise the
			 * VPN's own routes carry it. */
			(void)bind_device(fd, info.tun);
		}
		ensure_source(fd, family, src);
		return 0;
	default:
		return 0;
	}
}

int tawcroot_netpol_hiding(struct tawc_np_hide *out)
{
	memset(out, 0, sizeof *out);
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	size_t n = load(s);
	if (n == 0) return 0;
	const char *text = s->buf[1];
	struct tawc_np_info info;
	tawc_np_info(text, n, &info);
	if (!info.hide) return 0;
	out->tun = info.tun;
	struct cursor c = { text, text + n };
	while (c.p < c.end && out->n_shown < 8) {
		const char *t, *a;
		size_t tn = token(&c, &t);
		if (tok_is(t, tn, "show")) {
			size_t an = token(&c, &a);
			uint32_t v;
			if (parse_ip4(a, an, &v)) out->shown[out->n_shown++] = v;
		}
		next_line(&c);
	}
	return 1;
}

/* Loopback is ifindex 1 in every network namespace. */
int tawcroot_netpol_keep_link(const struct tawc_np_hide *h, int32_t ifindex)
{
	return ifindex == 1 || (h->tun > 0 && ifindex == h->tun);
}

int tawcroot_netpol_keep_addr4(const struct tawc_np_hide *h, int32_t ifindex,
			       uint32_t addr)
{
	if (ifindex == 1) return 1;
	if (h->tun <= 0 || ifindex != h->tun) return 0;
	for (int i = 0; i < h->n_shown; i++)
		if (h->shown[i] == addr) return 1;
	return 0;
}
