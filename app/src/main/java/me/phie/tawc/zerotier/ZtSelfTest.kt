package me.phie.tawc.zerotier

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import java.util.concurrent.TimeUnit

/**
 * The start gate's check that a route-all distro's connections really go
 * through the tunnel: one UDP packet to 192.0.2.1:9 (TEST-NET-1) from
 * inside the distro, exactly as any program's, which the bridge must see
 * arrive from the distro's route-all address (and drops). Nothing leaves
 * the phone. Fails when tawcroot couldn't tie the socket to the tunnel.
 */
object ZtSelfTest {
    private const val PROBE = "bash -c 'printf x > /dev/udp/192.0.2.1/9'"
    private const val WAIT_MS = 8_000L

    suspend fun run(context: Context, distroId: String, expectSrc: String): Boolean = withContext(Dispatchers.IO) {
        val store = InstallationStore(context)
        val inst = store.load(distroId) ?: return@withContext false
        // The policy is tawcroot's; other methods can't route all traffic.
        val method = InstallationMethod.forKey(context, inst.method) as? TawcrootMethod ?: return@withContext false
        val start = System.currentTimeMillis()
        val proc = runCatching { method.startInside(store.rootfsDir(distroId).absolutePath, PROBE, null) }.getOrNull()
            ?: return@withContext false
        runCatching {
            proc.outputStream.close()
            proc.waitFor(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        proc.destroy()
        val deadline = start + WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            val node = ZeroTier.state.value.node
            if (node.selftestSrc == expectSrc && node.selftestAt >= start - 2_000) return@withContext true
            delay(200)
        }
        false
    }
}
