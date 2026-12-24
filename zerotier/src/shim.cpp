// Flat C API over the ZeroTierOne core for TAWC's Rust driver
// (src/ffi.rs mirrors these declarations). Converts the core's structs
// (sockaddr_storage, ZT_VirtualNetworkConfig) to small plain ones so the
// Rust side never depends on their layout. Every call happens on the
// driver's single thread; callbacks run synchronously inside those calls.

#include <AES.hpp>
#include <Network.hpp>
#include <Node.hpp>
#include <ZeroTierOne.h>

#include <arpa/inet.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>

extern "C" {

struct tzt_addr {
	uint8_t family; // 4, 6, or 0 for none
	uint8_t pad;
	uint16_t port; // for assigned addresses and route targets: prefix bits
	uint8_t ip[16];
};

struct tzt_route {
	struct tzt_addr target;
	struct tzt_addr via;
	uint16_t flags;
	uint16_t metric;
};

struct tzt_netinfo {
	uint64_t nwid;
	uint64_t mac;
	char name[ZT_MAX_NETWORK_SHORT_NAME_LENGTH + 1];
	int status;
	int type;
	unsigned int mtu;
	int broadcast;
	unsigned int addr_count;
	struct tzt_addr addrs[ZT_MAX_ZT_ASSIGNED_ADDRESSES];
	unsigned int route_count;
	struct tzt_route routes[ZT_MAX_NETWORK_ROUTES];
	char dns_domain[128];
	unsigned int dns_count;
	struct tzt_addr dns[ZT_MAX_DNS_SERVERS];
};

struct tzt_callbacks {
	void* ctx;
	int (*state_get)(void* ctx, int type, uint64_t id0, uint64_t id1, void* buf, unsigned int len);
	void (*state_put)(void* ctx, int type, uint64_t id0, uint64_t id1, const void* data, int len);
	int (*wire_send)(void* ctx, int64_t sock, const struct tzt_addr* to, const void* data, unsigned int len, unsigned int ttl);
	void (*frame)(void* ctx, uint64_t nwid, uint64_t src, uint64_t dst, unsigned int ethertype, const void* data, unsigned int len);
	void (*net_config)(void* ctx, uint64_t nwid, int op, const struct tzt_netinfo* info);
	void (*event)(void* ctx, int event);
	int (*path_check)(void* ctx, const struct tzt_addr* addr);
};

} // extern "C"

namespace {

void to_tzt(const struct sockaddr_storage* ss, struct tzt_addr* out)
{
	memset(out, 0, sizeof(*out));
	if (ss->ss_family == AF_INET) {
		const struct sockaddr_in* in = reinterpret_cast<const struct sockaddr_in*>(ss);
		out->family = 4;
		out->port = ntohs(in->sin_port);
		memcpy(out->ip, &in->sin_addr, 4);
	}
	else if (ss->ss_family == AF_INET6) {
		const struct sockaddr_in6* in6 = reinterpret_cast<const struct sockaddr_in6*>(ss);
		out->family = 6;
		out->port = ntohs(in6->sin6_port);
		memcpy(out->ip, &in6->sin6_addr, 16);
	}
}

void from_tzt(const struct tzt_addr* a, struct sockaddr_storage* out)
{
	memset(out, 0, sizeof(*out));
	if (a->family == 4) {
		struct sockaddr_in* in = reinterpret_cast<struct sockaddr_in*>(out);
		in->sin_family = AF_INET;
		in->sin_port = htons(a->port);
		memcpy(&in->sin_addr, a->ip, 4);
	}
	else if (a->family == 6) {
		struct sockaddr_in6* in6 = reinterpret_cast<struct sockaddr_in6*>(out);
		in6->sin6_family = AF_INET6;
		in6->sin6_port = htons(a->port);
		memcpy(&in6->sin6_addr, a->ip, 16);
	}
}

void to_netinfo(const ZT_VirtualNetworkConfig* c, struct tzt_netinfo* out)
{
	memset(out, 0, sizeof(*out));
	out->nwid = c->nwid;
	out->mac = c->mac;
	strncpy(out->name, c->name, sizeof(out->name) - 1);
	out->status = static_cast<int>(c->status);
	out->type = static_cast<int>(c->type);
	out->mtu = c->mtu;
	out->broadcast = c->broadcastEnabled;
	out->addr_count = c->assignedAddressCount < ZT_MAX_ZT_ASSIGNED_ADDRESSES ? c->assignedAddressCount : ZT_MAX_ZT_ASSIGNED_ADDRESSES;
	for (unsigned int i = 0; i < out->addr_count; ++i)
		to_tzt(&c->assignedAddresses[i], &out->addrs[i]);
	out->route_count = c->routeCount < ZT_MAX_NETWORK_ROUTES ? c->routeCount : ZT_MAX_NETWORK_ROUTES;
	for (unsigned int i = 0; i < out->route_count; ++i) {
		to_tzt(&c->routes[i].target, &out->routes[i].target);
		to_tzt(&c->routes[i].via, &out->routes[i].via);
		out->routes[i].flags = c->routes[i].flags;
		out->routes[i].metric = c->routes[i].metric;
	}
	strncpy(out->dns_domain, c->dns.domain, sizeof(out->dns_domain) - 1);
	for (unsigned int i = 0; i < ZT_MAX_DNS_SERVERS; ++i) {
		if (c->dns.server_addr[i].ss_family == AF_INET || c->dns.server_addr[i].ss_family == AF_INET6)
			to_tzt(&c->dns.server_addr[i], &out->dns[out->dns_count++]);
	}
}

const struct tzt_callbacks* cbs(void* uptr)
{
	return static_cast<const struct tzt_callbacks*>(uptr);
}

int cb_state_get(ZT_Node*, void* uptr, void*, enum ZT_StateObjectType type, const uint64_t id[2], void* buf, unsigned int len)
{
	const struct tzt_callbacks* c = cbs(uptr);
	return c->state_get(c->ctx, static_cast<int>(type), id[0], id[1], buf, len);
}

void cb_state_put(ZT_Node*, void* uptr, void*, enum ZT_StateObjectType type, const uint64_t id[2], const void* data, int len)
{
	const struct tzt_callbacks* c = cbs(uptr);
	c->state_put(c->ctx, static_cast<int>(type), id[0], id[1], data, len);
}

int cb_wire_send(ZT_Node*, void* uptr, void*, int64_t sock, const struct sockaddr_storage* to, const void* data, unsigned int len, unsigned int ttl)
{
	const struct tzt_callbacks* c = cbs(uptr);
	struct tzt_addr a;
	to_tzt(to, &a);
	if (a.family == 0)
		return -1;
	return c->wire_send(c->ctx, sock, &a, data, len, ttl);
}

void cb_frame(ZT_Node*, void* uptr, void*, uint64_t nwid, void**, uint64_t src, uint64_t dst, unsigned int ethertype, unsigned int, const void* data, unsigned int len)
{
	const struct tzt_callbacks* c = cbs(uptr);
	c->frame(c->ctx, nwid, src, dst, ethertype, data, len);
}

int cb_net_config(ZT_Node*, void* uptr, void*, uint64_t nwid, void**, enum ZT_VirtualNetworkConfigOperation op, const ZT_VirtualNetworkConfig* conf)
{
	const struct tzt_callbacks* c = cbs(uptr);
	if (conf) {
		// About 7 KB: on the heap, the callback may run on a small stack.
		struct tzt_netinfo* info = new struct tzt_netinfo;
		to_netinfo(conf, info);
		c->net_config(c->ctx, nwid, static_cast<int>(op), info);
		delete info;
	}
	else {
		c->net_config(c->ctx, nwid, static_cast<int>(op), nullptr);
	}
	return 0;
}

void cb_event(ZT_Node*, void* uptr, void*, enum ZT_Event event, const void*)
{
	const struct tzt_callbacks* c = cbs(uptr);
	c->event(c->ctx, static_cast<int>(event));
}

int cb_path_check(ZT_Node*, void* uptr, void*, uint64_t, int64_t, const struct sockaddr_storage* addr)
{
	const struct tzt_callbacks* c = cbs(uptr);
	struct tzt_addr a;
	to_tzt(addr, &a);
	return c->path_check(c->ctx, &a);
}

} // namespace

extern "C" {

// `callbacks` must outlive the node.
void* tzt_node_new(const struct tzt_callbacks* callbacks, int64_t now, int* rc)
{
	struct ZT_Node_Callbacks zc;
	memset(&zc, 0, sizeof(zc));
	zc.version = 0;
	zc.statePutFunction = cb_state_put;
	zc.stateGetFunction = cb_state_get;
	zc.wirePacketSendFunction = cb_wire_send;
	zc.virtualNetworkFrameFunction = cb_frame;
	zc.virtualNetworkConfigFunction = cb_net_config;
	zc.eventCallback = cb_event;
	zc.pathCheckFunction = cb_path_check;
	zc.pathLookupFunction = nullptr;
	struct ZT_Node_Config config;
	memset(&config, 0, sizeof(config));
	ZT_Node* node = nullptr;
	enum ZT_ResultCode r = ZT_Node_new(&node, &config, const_cast<struct tzt_callbacks*>(callbacks), nullptr, &zc, now);
	*rc = static_cast<int>(r);
	if (r != ZT_RESULT_OK)
		return nullptr;
	return node;
}

void tzt_node_delete(void* node)
{
	ZT_Node_delete(static_cast<ZT_Node*>(node));
}

int tzt_process_wire(void* node, int64_t now, int64_t sock, const struct tzt_addr* from, const void* data, unsigned int len, int64_t* next)
{
	struct sockaddr_storage ss;
	from_tzt(from, &ss);
	volatile int64_t n = *next;
	int r = static_cast<int>(ZT_Node_processWirePacket(static_cast<ZT_Node*>(node), nullptr, now, sock, &ss, data, len, &n));
	*next = n;
	return r;
}

int tzt_process_frame(void* node, int64_t now, uint64_t nwid, uint64_t src, uint64_t dst, unsigned int ethertype, const void* data, unsigned int len, int64_t* next)
{
	volatile int64_t n = *next;
	int r = static_cast<int>(ZT_Node_processVirtualNetworkFrame(static_cast<ZT_Node*>(node), nullptr, now, nwid, src, dst, ethertype, 0, data, len, &n));
	*next = n;
	return r;
}

int tzt_process_background(void* node, int64_t now, int64_t* next)
{
	volatile int64_t n = *next;
	int r = static_cast<int>(ZT_Node_processBackgroundTasks(static_cast<ZT_Node*>(node), nullptr, now, &n));
	*next = n;
	return r;
}

int tzt_join(void* node, uint64_t nwid)
{
	return static_cast<int>(ZT_Node_join(static_cast<ZT_Node*>(node), nwid, nullptr, nullptr));
}

void tzt_request_config(void* node, uint64_t nwid)
{
	try {
		ZeroTier::SharedPtr<ZeroTier::Network> n(static_cast<ZeroTier::Node*>(node)->network(nwid));
		if (n)
			n->requestConfiguration(nullptr);
	}
	catch (...) {
	} // asked again within 5 s
}

int tzt_leave(void* node, uint64_t nwid)
{
	return static_cast<int>(ZT_Node_leave(static_cast<ZT_Node*>(node), nwid, nullptr, nullptr));
}

int tzt_multicast_subscribe(void* node, uint64_t nwid, uint64_t mac, unsigned long adi)
{
	return static_cast<int>(ZT_Node_multicastSubscribe(static_cast<ZT_Node*>(node), nullptr, nwid, mac, adi));
}

int tzt_multicast_unsubscribe(void* node, uint64_t nwid, uint64_t mac, unsigned long adi)
{
	return static_cast<int>(ZT_Node_multicastUnsubscribe(static_cast<ZT_Node*>(node), nwid, mac, adi));
}

uint64_t tzt_address(void* node)
{
	return ZT_Node_address(static_cast<ZT_Node*>(node));
}

int tzt_online(void* node)
{
	ZT_NodeStatus st;
	memset(&st, 0, sizeof(st));
	ZT_Node_status(static_cast<ZT_Node*>(node), &st);
	return st.online;
}

// 1 and `out` filled when the network is joined, else 0.
int tzt_network_info(void* node, uint64_t nwid, struct tzt_netinfo* out)
{
	ZT_VirtualNetworkConfig* c = ZT_Node_networkConfig(static_cast<ZT_Node*>(node), nwid);
	if (! c)
		return 0;
	to_netinfo(c, out);
	ZT_Node_freeQueryResult(static_cast<ZT_Node*>(node), c);
	return 1;
}

// Latency in ms of the best direct path to `address`, -1 when unknown,
// -2 when the peer has no live path.
int tzt_peer_latency(void* node, uint64_t address)
{
	ZT_PeerList* pl = ZT_Node_peers(static_cast<ZT_Node*>(node));
	if (! pl)
		return -1;
	int result = -1;
	for (unsigned long i = 0; i < pl->peerCount; ++i) {
		if (pl->peers[i].address == address) {
			result = pl->peers[i].pathCount > 0 ? pl->peers[i].latency : -2;
			break;
		}
	}
	ZT_Node_freeQueryResult(static_cast<ZT_Node*>(node), pl);
	return result;
}

int tzt_hardware_aes(void)
{
	return ZeroTier::AES::accelerated();
}

unsigned int tzt_netinfo_size(void)
{
	return sizeof(struct tzt_netinfo);
}

int tzt_add_local_address(void* node, const struct tzt_addr* addr)
{
	struct sockaddr_storage ss;
	from_tzt(addr, &ss);
	return ZT_Node_addLocalInterfaceAddress(static_cast<ZT_Node*>(node), &ss);
}

void tzt_clear_local_addresses(void* node)
{
	ZT_Node_clearLocalInterfaceAddresses(static_cast<ZT_Node*>(node));
}

} // extern "C"
