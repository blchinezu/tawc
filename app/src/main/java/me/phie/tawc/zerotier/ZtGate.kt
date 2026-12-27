package me.phie.tawc.zerotier

import android.app.Activity
import android.content.Context
import android.content.Intent
import java.io.IOException

/**
 * The start gate: nothing of a distro linked to ZeroTier networks starts
 * until they are connected (or connected but off for the phone's Wi-Fi). UI entry points wrap their start in
 * [runWhenConnected]; process-spawning code calls [requireReady] as a
 * backstop for any path that skipped it.
 */
object ZtGate {
    private val pending = HashMap<Int, () -> Unit>()
    private var nextToken = 1

    /**
     * Runs [action] now when [distroId] has no networks or they're all
     * connected; otherwise opens [ZtConnectActivity], which connects them
     * (asking for the VPN permission if needed) and runs [action] after.
     * Main thread.
     */
    fun runWhenConnected(context: Context, distroId: String, action: () -> Unit) {
        // A network may be off for the Wi-Fi the phone is on.
        ZeroTier.checkWifi()
        if (ZeroTier.isReady(distroId)) {
            action()
            return
        }
        val token = nextToken++
        pending[token] = action
        val intent = ZtConnectActivity.intent(context, distroId, token)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        me.phie.tawc.Screens.start(context, intent)
    }

    /** The action waiting on [token], once. */
    internal fun take(token: Int): (() -> Unit)? = pending.remove(token)

    /** Throws when [distroId]'s networks aren't connected. Any thread. */
    @Throws(IOException::class)
    fun requireReady(distroId: String) {
        if (!ZeroTier.isReady(distroId)) {
            val names = ZeroTier.networksFor(distroId).joinToString { it.label }
            throw IOException("ZeroTier not connected: $names. Start it from TAWC.")
        }
    }

    /** The install id of a rootfs path (`.../distros/<id>/rootfs`), if it is one. */
    fun distroOfRootfs(rootfs: String): String? {
        val parts = rootfs.trimEnd('/').split('/')
        val n = parts.size
        return if (n >= 3 && parts[n - 1] == "rootfs" && parts[n - 3] == "distros") parts[n - 2] else null
    }
}
