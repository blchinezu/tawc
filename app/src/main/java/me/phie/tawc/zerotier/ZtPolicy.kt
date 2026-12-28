package me.phie.tawc.zerotier

import android.content.Context
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.util.atomicWriteText
import java.io.File

/**
 * The per-distro network policy tawcroot enforces
 * (`<appData>/distros/<id>/netpolicy`; format in
 * tawcroot/include/net_policy.h). Written whenever what the tunnel carries
 * changes; absent when a distro needs nothing. `netpolicy-direct` next to it
 * is what the distro would have without networks of its own, for the
 * installs of sync that don't wait for them (notes/sync.md).
 */
object ZtPolicy {

    /**
     * [distroId]'s policy text, or null for none.
     *
     * [carried]: networks in the tunnel; [routeAll]: those connected with
     * "Route all traffic"; [shared]: those shared with all apps;
     * [tunIndex]: the tunnel interface (0 none).
     *
     * A shared network is like the phone's own: distros not linked to it
     * reach it (and, with route all, go out through it) as any app does,
     * except route-all distros, which stay inside their own networks. The
     * `tun` line's second field asks other distros to go around the
     * tunnel: only while its default route is TAWC's alone.
     *
     * A route-all distro whose network isn't carried gets `tun 0` and a
     * `route` line: every connection refused, even through a tunnel that
     * carries other networks.
     */
    fun build(
        distroId: String,
        networks: List<ZtNetwork>,
        carried: Map<String, ZtNetStatus>,
        routeAll: Set<String>,
        tunIndex: Int,
        shared: Set<String> = emptySet(),
    ): String? {
        val linked = networks.filter { distroId in it.distros }
        // Route-all by its settings or by how its network connected: such a
        // distro always gets a policy, refusing everything unless that
        // network is in the tunnel, connected with route all. Its
        // processes may outlive the connection (shutdown takes a moment,
        // a program can start while the network idles out).
        val allNet = linked.firstOrNull { it.id in routeAll } ?: linked.firstOrNull { it.routeAll }
        val tunnel = tunIndex > 0 && carried.isNotEmpty()
        if (!tunnel && allNet == null) return null
        val usable = tunnel && (allNet == null || (allNet.id in carried && allNet.id in routeAll))
        val default = usable && carried.keys.any { it in routeAll && it !in shared }
        val sb = StringBuilder()
        sb.append("tun ").append(if (usable) tunIndex else 0).append(' ').append(if (default) 1 else 0).append('\n')
        if (allNet != null) {
            val src = if (usable) carried[allNet.id]?.ipv4Addresses?.firstOrNull()?.ip ?: "0.0.0.0" else "0.0.0.0"
            sb.append("route ").append(src).append('\n')
            sb.append("hide\n")
        }
        if (usable) {
            for (n in linked) {
                val st = carried[n.id] ?: continue
                val src = st.ipv4Addresses.firstOrNull()?.ip ?: continue
                for (r in st.ranges) sb.append("allow ").append(r).append(' ').append(src).append('\n')
                if (allNet != null) for (a in st.ipv4Addresses) sb.append("show ").append(a.ip).append('\n')
            }
        }
        for ((id, st) in carried) {
            if (linked.any { it.id == id }) continue
            if (id in shared && allNet == null) continue
            for (r in st.ranges) sb.append("deny ").append(r).append('\n')
        }
        return sb.toString()
    }

    private val written = HashMap<String, String?>()

    /** Writes (or removes) every installed distro's policy. Main thread. */
    fun writeAll(
        context: Context,
        networks: List<ZtNetwork>,
        carried: Map<String, ZtNetStatus>,
        routeAll: Set<String>,
        tunIndex: Int,
        shared: Set<String> = emptySet(),
    ) {
        val store = InstallationStore(context)
        for (inst in store.list()) {
            write(store, inst.id, "netpolicy", build(inst.id, networks, carried, routeAll, tunIndex, shared))
            val unlinked = networks.map { it.copy(distros = it.distros - inst.id) }
            write(store, inst.id, "netpolicy-direct", build(inst.id, unlinked, carried, routeAll, tunIndex, shared))
        }
    }

    private fun write(store: InstallationStore, id: String, name: String, text: String?) {
        val file = File(store.installationDir(id), name)
        if (written.containsKey(file.path) && written[file.path] == text) return
        runCatching {
            if (text == null) file.delete() else atomicWriteText(file, text)
            written[file.path] = text
        }
    }
}
