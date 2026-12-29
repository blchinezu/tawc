package me.phie.tawc.terminal

import android.content.Context
import android.os.SystemClock
import me.phie.tawc.apps.AppCatalog
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.RootShell
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApps
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** What an SSH tile's window runs right now: read again for every connection, since a VPN or the tile may have changed. */
internal class SshConnection(
    val command: String,
    val passwords: PasswordTyper,
    /** With an entry machine. */
    val hop: EntryHop?,
    /** How many ssh end together with it, for [SshEnd.isLogout]. */
    val sshs: Int,
    /** The distro has no ssh. */
    val sshMissing: Boolean,
) {
    companion object {
        /** Null when the tile is gone. Blocking. */
        fun of(context: Context, installId: String, entryId: String): SshConnection? {
            val store = LauncherStore(context)
            val tile = store.load(installId)?.fields(entryId)?.ssh ?: return null
            val vpn = tile.vpn != null && WebApps.onVpn(context, installId)
            val rootfs = store.rootfs(installId)
            val configs = listOfNotNull(file(rootfs, "/root/.ssh/config")?.takeIf { it.length() < MAX_CONFIG }?.let { runCatching { it.readText() }.getOrNull() })
            return of(
                tile, vpn, store.passwords(installId).get(entryId), configs,
                sshMissing = file(rootfs, "/usr/bin/ssh") == null, now = SystemClock.elapsedRealtime(),
            )
        }

        /** From what the tile and the distro say; [configs]: the user's ssh settings. Pure. */
        fun of(tile: SshTile, vpn: Boolean, secrets: SshSecrets, configs: List<String>, sshMissing: Boolean, now: Long): SshConnection {
            val route = tile.route(vpn)
            val typed = route.entry != null && route.entry in typedOn
            return SshConnection(
                command = tile.command(route, keepAlive = !SshTile.setsKeepAlive(route.entry ?: route.command, configs), typed),
                hop = route.entry?.let { EntryHop(it, if (typed) tile.onEntry(route) else null, SshTile.hostIn(route.command), now) },
                // One that is typed ends before, at the entry machine's prompt.
                sshs = if (route.entry != null && !typed) 2 else 1,
                passwords = if (route.entry == null) {
                    PasswordTyper(secrets.get(vpn, SshSlot.MACHINE, route), null)
                } else {
                    PasswordTyper(secrets.get(vpn, SshSlot.ENTRY, route), secrets.get(vpn, SshSlot.MACHINE, route))
                },
                sshMissing = sshMissing,
            )
        }

        /** Entry machines that took no command with the login. */
        private val typedOn = ConcurrentHashMap.newKeySet<String>()

        /** From now on the command for [entry] is typed there. */
        fun typeOn(entry: String) {
            typedOn += entry
        }

        private fun file(rootfs: File, path: String): File? = RootShell.resolveInRootfs(rootfs, path)?.takeIf { it.isFile }

        /** Installs ssh in [installId]; null where TAWC doesn't know how. Blocking. */
        fun installCommand(context: Context, installId: String): String? {
            val family = InstallationStore(context).load(installId)?.let(DistroRegistry::forInstallation)?.appFamily ?: return null
            AppCatalog.syncGuestFiles(context)
            return "bash ${AppCatalog.GUEST_DIR}/run.sh $family pkg:${if (family == "debian") "openssh-client" else "openssh"}"
        }

        private const val MAX_CONFIG = 1L shl 20
    }
}
