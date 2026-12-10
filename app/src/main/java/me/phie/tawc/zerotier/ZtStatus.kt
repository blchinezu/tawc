package me.phie.tawc.zerotier

import org.json.JSONObject
import org.json.JSONTokener

/** A prefix like `10.147.17.5/24`. IPv4 only, as the bridge. */
data class ZtPrefix(val ip: String, val bits: Int) {
    private val value: Long? = ipv4(ip)

    /** The prefix's network address, e.g. `10.147.17.0` (what VpnService.addRoute wants). */
    val network: String?
        get() = value?.let { toIp(it and mask(bits)) }

    val isIpv4: Boolean get() = value != null

    fun overlaps(other: ZtPrefix): Boolean {
        val a = value ?: return false
        val b = other.value ?: return false
        val m = mask(minOf(bits, other.bits))
        return a and m == b and m
    }

    override fun toString() = "$ip/$bits"

    companion object {
        fun parse(s: String): ZtPrefix? {
            val ip = s.substringBefore('/')
            val bits = s.substringAfter('/', "").toIntOrNull() ?: return null
            if (bits !in 0..128) return null
            return ZtPrefix(ip, bits)
        }

        private fun ipv4(s: String): Long? {
            val parts = s.split('.')
            if (parts.size != 4) return null
            var v = 0L
            for (p in parts) {
                val n = p.toIntOrNull() ?: return null
                if (n !in 0..255) return null
                v = (v shl 8) or n.toLong()
            }
            return v
        }

        private fun mask(bits: Int): Long = if (bits <= 0) 0L else (0xffffffffL shl (32 - bits.coerceAtMost(32))) and 0xffffffffL

        private fun toIp(v: Long) = "${v shr 24 and 255}.${v shr 16 and 255}.${v shr 8 and 255}.${v and 255}"
    }
}

data class ZtRoute(val target: ZtPrefix, val via: String)

/** One joined network as the node reports it. */
data class ZtNetStatus(
    val id: String,
    val name: String,
    /** `OK`, `ACCESS_DENIED`, `REQUESTING_CONFIGURATION`, ... */
    val status: String,
    val mtu: Int,
    val addresses: List<ZtPrefix>,
    val routes: List<ZtRoute>,
    /** Route-all networks in the tunnel: the exit node and whether it answers. */
    val exit: String = "",
    val exitOk: Boolean = false,
    /** DNS pushed by Central (used for networks shared with all apps). */
    val dnsServers: List<String> = emptyList(),
    val dnsDomain: String = "",
) {
    val ipv4Addresses: List<ZtPrefix> get() = addresses.filter { it.isIpv4 }
    val usable: Boolean get() = status == "OK" && ipv4Addresses.isNotEmpty()

    /** The gateway of the default route Central pushes, if any. */
    val defaultVia: String?
        get() = routes.firstOrNull { it.target.bits == 0 && it.target.isIpv4 && it.via.isNotEmpty() }?.via

    /** Subnets and managed routes, without default routes. */
    val ranges: List<ZtPrefix>
        get() = (ipv4Addresses + routes.map { it.target }.filter { it.isIpv4 })
            .filter { it.bits > 0 }
            .mapNotNull { p -> p.network?.let { ZtPrefix(it, p.bits) } }
            .distinctBy { it.toString() }
}

/** The node's status snapshot (`tawc_zerotier::Snapshot`). */
data class ZtNodeStatus(
    val running: Boolean = false,
    val address: String = "",
    val online: Boolean = false,
    val tunnel: Boolean = false,
    /** The tunnel interface (for tawcroot's policy); 0 when none. */
    val tunIndex: Int = 0,
    val networks: Map<String, ZtNetStatus> = emptyMap(),
    /** The last self-test packet's source, and when (epoch ms, 0 never). */
    val selftestSrc: String = "",
    val selftestAt: Long = 0,
) {
    companion object {
        fun parse(json: String): ZtNodeStatus {
            val o = runCatching { JSONTokener(json).nextValue() as? JSONObject }.getOrNull() ?: return ZtNodeStatus()
            val nets = LinkedHashMap<String, ZtNetStatus>()
            val arr = o.optJSONArray("networks")
            if (arr != null) for (i in 0 until arr.length()) {
                val n = arr.optJSONObject(i) ?: continue
                val id = n.optString("id")
                val addrs = n.optJSONArray("addresses")
                val routes = n.optJSONArray("routes")
                nets[id] = ZtNetStatus(
                    id = id,
                    name = n.optString("name"),
                    status = n.optString("status"),
                    mtu = n.optInt("mtu", 2800),
                    addresses = buildList {
                        if (addrs != null) for (j in 0 until addrs.length()) ZtPrefix.parse(addrs.optString(j))?.let(::add)
                    },
                    routes = buildList {
                        if (routes != null) for (j in 0 until routes.length()) {
                            val r = routes.optJSONObject(j) ?: continue
                            val target = ZtPrefix.parse(r.optString("target")) ?: continue
                            add(ZtRoute(target, r.optString("via")))
                        }
                    },
                    exit = n.optString("exit"),
                    exitOk = n.optBoolean("exit_ok"),
                    dnsServers = buildList {
                        val d = n.optJSONArray("dns_servers")
                        if (d != null) for (j in 0 until d.length()) d.optString(j).takeIf { it.isNotEmpty() }?.let(::add)
                    },
                    dnsDomain = n.optString("dns_domain"),
                )
            }
            return ZtNodeStatus(
                running = o.optBoolean("running"),
                address = o.optString("address"),
                online = o.optBoolean("online"),
                tunnel = o.optBoolean("tunnel"),
                tunIndex = o.optInt("tun_index"),
                networks = nets,
                selftestSrc = o.optString("selftest_src"),
                selftestAt = o.optLong("selftest_at"),
            )
        }
    }
}

/** What [ZtVpnService] establishes: the networks it carries and how. */
data class ZtTunnelSpec(
    val networkIds: List<String>,
    val addresses: List<ZtPrefix>,
    /** Route targets (network addresses with prefix bits). */
    val routes: List<ZtPrefix>,
    val mtu: Int,
    /** Carried networks routing all traffic through their exit node. */
    val routeAllIds: List<String> = emptyList(),
    /** Some carried network is shared: the tunnel covers every app. */
    val allApps: Boolean = false,
    val dnsServers: List<String> = emptyList(),
    val searchDomains: List<String> = emptyList(),
) {
    val hasDefaultRoute: Boolean get() = routeAllIds.isNotEmpty()

    /** The default route is TAWC's alone: TAWC's own process goes around it. */
    val bypassApp: Boolean get() = hasDefaultRoute && !allApps

    companion object {
        const val MIN_MTU = 1280
        const val MAX_MTU = 2800
        val DEFAULT_ROUTE = ZtPrefix("0.0.0.0", 0)

        /**
         * The tunnel for [nets].
         *
         * Covering only TAWC: their subnets and managed routes, or just a
         * default route once any of [routeAll] is among them.
         *
         * Covering every app (some of [shared] is among them): routes only
         * for the shared networks (a default route if one of them routes
         * all), so other apps never reach the rest; TAWC's distros still
         * do, their sockets being tied to the interface (tawcroot). DNS
         * from the shared networks.
         *
         * Addresses: all of them, route-all and shared networks first, so
         * the kernel picks those as source for traffic it routes by
         * default. MTU: from the route-all (else shared) networks when there
         * are some, so others coming and going leave it alone.
         */
        fun of(nets: List<ZtNetStatus>, routeAll: Set<String> = emptySet(), shared: Set<String> = emptySet()): ZtTunnelSpec {
            val all = nets.filter { it.id in routeAll }.map { it.id }.sorted()
            val sharedNets = nets.filter { it.id in shared }
            val allApps = sharedNets.isNotEmpty()
            val routes = when {
                all.isNotEmpty() -> listOf(DEFAULT_ROUTE)
                allApps -> sharedNets.flatMap { it.ranges }.distinctBy { it.toString() }
                else -> nets.flatMap { it.ranges }.distinctBy { it.toString() }
            }
            val mtuFrom = nets.filter { it.id in routeAll }.ifEmpty { sharedNets }.ifEmpty { nets }
            val mtu = mtuFrom.minOfOrNull { it.mtu }?.coerceIn(MIN_MTU, MAX_MTU) ?: MAX_MTU
            fun rank(n: ZtNetStatus) = (if (n.id in routeAll) 0 else 2) + (if (n.id in shared) 0 else 1)
            return ZtTunnelSpec(
                networkIds = nets.map { it.id }.sorted(),
                addresses = nets.sortedBy(::rank).flatMap { it.ipv4Addresses },
                routes = routes,
                mtu = mtu,
                routeAllIds = all,
                allApps = allApps,
                dnsServers = sharedNets.flatMap { it.dnsServers }.distinct(),
                searchDomains = sharedNets.map { it.dnsDomain }.filter { it.isNotEmpty() }.distinct(),
            )
        }

        /** The first network in [nets] whose ranges overlap an earlier one's, with that earlier one. */
        fun firstOverlap(nets: List<ZtNetStatus>): Pair<ZtNetStatus, ZtNetStatus>? {
            for (i in nets.indices) for (j in 0 until i) {
                val a = nets[i].ipv4Addresses + nets[i].routes.map { it.target }
                val b = nets[j].ipv4Addresses + nets[j].routes.map { it.target }
                if (a.any { x -> x.bits > 0 && b.any { y -> y.bits > 0 && x.overlaps(y) } }) return nets[i] to nets[j]
            }
            return null
        }
    }
}
