package me.phie.tawc.zerotier

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod

/**
 * The start gate's check that a route-all distro's connections really go
 * through the tunnel: a UDP packet and a TCP connection to 192.0.2.1:9
 * (TEST-NET-1) from inside the distro, exactly as any program's, which the
 * bridge must see arrive from the distro's route-all address (and drops).
 * Nothing leaves the phone. Fails when tawcroot couldn't keep one of the
 * sockets in the tunnel.
 *
 * Repeated until it arrives: Android reports a VPN as up some 40 ms before
 * its routes exist, and until then a socket that isn't bound to the
 * interface is refused.
 */
object ZtSelfTest {
    /** Nobody answers the TCP connection, so each try gets a second. */
    private const val PROBE = "exec bash -c 'while :; do printf x > /dev/udp/192.0.2.1/9; " +
        "timeout 1 bash -c \"printf x > /dev/tcp/192.0.2.1/9\"; sleep 0.2; done'"
    private const val WAIT_MS = 8_000L

    /** Null when both arrived, else why not. */
    suspend fun run(context: Context, distroId: String, expectSrc: String): String? = withContext(Dispatchers.IO) {
        val lost = context.getString(R.string.zt_selftest_lost)
        val store = InstallationStore(context)
        val inst = store.load(distroId) ?: return@withContext lost
        // The policy is tawcroot's; other methods can't route all traffic.
        val method = InstallationMethod.forKey(context, inst.method) as? TawcrootMethod ?: return@withContext lost
        val start = System.currentTimeMillis()
        val proc = try {
            method.startInside(store.rootfsDir(distroId).absolutePath, PROBE, null)
        } catch (e: Exception) {
            return@withContext e.message ?: lost
        }
        runCatching { proc.outputStream.close() }
        try {
            while (System.currentTimeMillis() < start + WAIT_MS) {
                val node = ZeroTier.state.value.node
                if (node.selftestSrc == expectSrc && node.selftestAt >= start) return@withContext null
                delay(100)
            }
            val node = ZeroTier.state.value.node
            if (node.selftestAt >= start) return@withContext context.getString(R.string.zt_selftest_source, node.selftestSrc)
            // Far less than the pipe holds, so it never blocked the loop.
            val err = proc.errorStream
            errors(String(ByteArray(err.available()).also { err.read(it) })) ?: lost
        } finally {
            proc.destroy()
        }
    }

    /** What bash said about the connections, each once: `udp: Network is unreachable`. */
    internal fun errors(stderr: String): String? =
        ERROR.findAll(stderr).map { "${it.groupValues[1]}: ${it.groupValues[2]}" }.distinct().joinToString(", ").ifEmpty { null }

    private val ERROR = Regex("/dev/(udp|tcp)/[^:]*: (.+)")
}
