/* Unit tests for the net policy's pure parsing and classification
 * (src/net_policy.c, include/net_policy.h). */

#include <cleat/test.h>
#include <stdint.h>
#include <string.h>

#include "net_policy.h"

#define IP(a, b, c, d) ((uint32_t)(a) << 24 | (uint32_t)(b) << 16 | (uint32_t)(c) << 8 | (uint32_t)(d))

static const char ROUTE_ALL[] =
	"tun 17 1\n"
	"route 10.147.19.5\n"
	"hide\n"
	"allow 10.147.19.0/24 10.147.19.5\n"
	"allow 10.147.17.0/24 10.147.17.5\n"
	"allow 192.168.5.0/24 10.147.17.5\n"
	"deny 10.147.20.0/24\n"
	"show 10.147.19.5\n"
	"show 10.147.17.5\n";

static const char UNLINKED[] =
	"tun 17 1\n"
	"deny 10.147.19.0/24\n"
	"deny 10.147.17.0/24\n";

static const uint8_t V6[16] = { 0x26, 0x06, 0x47, 0, [15] = 1 };
static const uint8_t V6_LOOPBACK[16] = { [15] = 1 };

static int classify(const char *text, uint32_t dst, uint32_t *src)
{
	*src = 0;
	return tawc_np_classify4(text, strlen(text), dst, src);
}

test(net_policy_info)
{
	struct tawc_np_info i;
	tawc_np_info(ROUTE_ALL, strlen(ROUTE_ALL), &i);
	test_int_eq(i.tun, 17);
	test_int_eq(i.dflt, 1);
	test_int_eq(i.route, 1);
	test_int_eq(i.route_src == IP(10, 147, 19, 5), 1);
	test_int_eq(i.hide, 1);

	tawc_np_info("", 0, &i);
	test_int_eq(i.tun, 0);
	test_int_eq(i.route, 0);
	test_int_eq(i.hide, 0);
}

test(net_policy_route_all)
{
	uint32_t src;
	/* Internet: through the tunnel from the route-all address. */
	test_int_eq(classify(ROUTE_ALL, IP(8, 8, 8, 8), &src), TAWC_NP_TUNNEL);
	test_int_eq(src == IP(10, 147, 19, 5), 1);
	/* A linked network's range, and its managed route: its address. */
	test_int_eq(classify(ROUTE_ALL, IP(10, 147, 17, 9), &src), TAWC_NP_TUNNEL);
	test_int_eq(src == IP(10, 147, 17, 5), 1);
	test_int_eq(classify(ROUTE_ALL, IP(192, 168, 5, 1), &src), TAWC_NP_TUNNEL);
	test_int_eq(src == IP(10, 147, 17, 5), 1);
	/* Another distro's network: refused. */
	test_int_eq(classify(ROUTE_ALL, IP(10, 147, 20, 1), &src), TAWC_NP_REFUSE);
	/* Loopback stays local, even for a route-all distro. */
	test_int_eq(classify(ROUTE_ALL, IP(127, 0, 0, 1), &src), TAWC_NP_NONE);
	test_int_eq(classify(ROUTE_ALL, IP(127, 8, 9, 10), &src), TAWC_NP_NONE);
	test_int_eq(tawc_np_classify6(ROUTE_ALL, strlen(ROUTE_ALL), V6_LOOPBACK), TAWC_NP_NONE);
	/* No IPv6. */
	test_int_eq(tawc_np_classify6(ROUTE_ALL, strlen(ROUTE_ALL), V6), TAWC_NP_REFUSE);
}

test(net_policy_unlinked)
{
	uint32_t src;
	test_int_eq(classify(UNLINKED, IP(10, 147, 19, 7), &src), TAWC_NP_REFUSE);
	/* Around the tunnel while it carries a default route. */
	test_int_eq(classify(UNLINKED, IP(1, 1, 1, 1), &src), TAWC_NP_PROTECT);
	test_int_eq(tawc_np_classify6(UNLINKED, strlen(UNLINKED), V6), TAWC_NP_PROTECT);
	/* Without a default route, nothing to do. */
	static const char NO_DEFAULT[] = "tun 17 0\ndeny 10.147.19.0/24\n";
	test_int_eq(classify(NO_DEFAULT, IP(1, 1, 1, 1), &src), TAWC_NP_NONE);
	test_int_eq(tawc_np_classify6(NO_DEFAULT, strlen(NO_DEFAULT), V6), TAWC_NP_NONE);
}

test(net_policy_longest_prefix_wins)
{
	static const char P[] =
		"tun 3 0\n"
		"deny 10.0.0.0/8\n"
		"allow 10.147.17.0/24 10.147.17.5\n";
	uint32_t src;
	test_int_eq(classify(P, IP(10, 147, 17, 2), &src), TAWC_NP_TUNNEL);
	test_int_eq(classify(P, IP(10, 1, 1, 1), &src), TAWC_NP_REFUSE);
}

test(net_policy_junk_is_ignored)
{
	static const char P[] =
		"bogus line here\n"
		"allow 300.1.1.1/24 10.0.0.1\n"
		"allow 10.0.0.0/40 10.0.0.1\n"
		"deny nonsense\n"
		"tun x y\n"
		"route 10.1\n";
	uint32_t src;
	test_int_eq(classify(P, IP(10, 0, 0, 1), &src), TAWC_NP_NONE);
	struct tawc_np_info i;
	tawc_np_info(P, strlen(P), &i);
	test_int_eq(i.tun, 0);
	test_int_eq(i.route, 0);
}

test(net_policy_shown)
{
	test_int_eq(tawc_np_shown4(ROUTE_ALL, strlen(ROUTE_ALL), IP(10, 147, 17, 5)), 1);
	test_int_eq(tawc_np_shown4(ROUTE_ALL, strlen(ROUTE_ALL), IP(10, 147, 20, 5)), 0);

	struct tawc_np_hide h = { .tun = 17, .shown = { IP(10, 147, 19, 5) }, .n_shown = 1 };
	test_int_eq(tawcroot_netpol_keep_link(&h, 1), 1);
	test_int_eq(tawcroot_netpol_keep_link(&h, 17), 1);
	test_int_eq(tawcroot_netpol_keep_link(&h, 5), 0);
	test_int_eq(tawcroot_netpol_keep_addr4(&h, 17, IP(10, 147, 19, 5)), 1);
	test_int_eq(tawcroot_netpol_keep_addr4(&h, 17, IP(10, 147, 20, 5)), 0);
	test_int_eq(tawcroot_netpol_keep_addr4(&h, 5, IP(192, 168, 1, 9)), 0);
	test_int_eq(tawcroot_netpol_keep_addr4(&h, 1, IP(127, 0, 0, 1)), 1);
}
