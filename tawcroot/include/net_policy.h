/* Per-distro network policy for TAWC's ZeroTier networks
 * (notes/zerotier.md, "Route all traffic"). TAWC writes
 * `<appData>/distros/<id>/netpolicy` for every distro while a ZeroTier
 * tunnel exists; tawcroot reads it at each inet socket(), connect() and
 * addressed send. No file: no policy, nothing changes.
 *
 * File format, one directive per line, fields separated by spaces:
 *   tun <ifindex> <default>   the tunnel; <default> 1 when it carries a
 *                             default route (ifindex 0: no tunnel)
 *   route <ipv4>              route-all distro: everything goes through
 *                             the tunnel from this source address
 *   hide                      show only loopback and the tunnel, and on
 *                             the tunnel only the `show` addresses
 *   allow <ipv4>/<bits> <src> reachable through the tunnel from <src>
 *   deny <ipv4>/<bits>        a TAWC network this distro may not reach
 *   show <ipv4>               an address left visible when hiding
 * Unknown directives are ignored. Loopback is never touched. */
#pragma once

#include <stddef.h>
#include <stdint.h>

enum tawc_np_action {
	TAWC_NP_NONE = 0,     /* normal routing */
	TAWC_NP_REFUSE,       /* fail with ENETUNREACH */
	TAWC_NP_TUNNEL,       /* through the tunnel, source src4 */
	TAWC_NP_PROTECT,      /* around the tunnel (VpnService.protect) */
};

struct tawc_np_info {
	int32_t  tun;         /* tunnel ifindex, 0 none */
	int      dflt;        /* tunnel carries a default route */
	int      route;       /* route-all distro */
	uint32_t route_src;   /* host order */
	int      hide;
};

/* Pure parsing (unit-tested). Addresses are host-order uint32. */
void tawc_np_info(const char *text, size_t n, struct tawc_np_info *out);
/* For an IPv4 destination: the action, and the source for TUNNEL. */
int  tawc_np_classify4(const char *text, size_t n, uint32_t dst,
		       uint32_t *src);
/* For a native IPv6 destination (not v4-mapped), 16 bytes. */
int  tawc_np_classify6(const char *text, size_t n, const uint8_t *dst);
/* When hiding: may this tunnel address be shown? */
int  tawc_np_shown4(const char *text, size_t n, uint32_t addr);

/* 1 with tawcroot's `-d`, for this process and what it starts: the policy
 * is `netpolicy-direct` instead, the one of a distro without networks of
 * its own. TAWC installs packages with it when the user doesn't want to
 * wait for the distro's network (notes/sync.md). */
extern int tawcroot_policy_direct;

/* Handler glue. */

/* After accept() returned `fd`: 1 when a route-all distro's server
 * got a connection from outside loopback and its networks (`fd` is then
 * closed), else 0. */
int tawcroot_netpol_accepted(int fd);

/* Before connect / an addressed send of `fd`: 0 to go ahead, or a
 * negative errno. `addr` is the handler's copy of the guest's sockaddr
 * (`len` bytes, 0: none). Non-inet addresses return 0 at once. */
long tawcroot_netpol_dest(int fd, const void *addr, long len);

/* rtnetlink filtering: fills `info` and returns 1 when interfaces must
 * be hidden; the caller then keeps only what tawcroot_netpol_keep_*
 * allow. `text`/`n` stay valid in the caller's buffer. */
struct tawc_np_hide {
	int32_t  tun;
	uint32_t shown[8];    /* host order */
	int      n_shown;
};
int tawcroot_netpol_hiding(struct tawc_np_hide *out);
int tawcroot_netpol_keep_link(const struct tawc_np_hide *h, int32_t ifindex);
int tawcroot_netpol_keep_addr4(const struct tawc_np_hide *h, int32_t ifindex,
			       uint32_t addr);
