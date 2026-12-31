package me.phie.tawc.apk

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import me.phie.tawc.R
import me.phie.tawc.Screens
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import me.phie.tawc.notify.GuestFiles
import me.phie.tawc.sync.GuestPaths
import java.io.File

/**
 * "Android Installer" on a distro's session bus: file managers hand it the
 * Android apps the user opens (`org.freedesktop.Application`), `open-apk`
 * does it for what doesn't know that. Shares the connection with
 * [me.phie.tawc.notify.NotificationServer]. [open] gets paths and addresses
 * as the guest has them.
 */
internal class ApkOpener(private val conn: DBusConnection, private val open: (List<String>) -> Unit) {
    /** Own the name. False if something else holds it. */
    fun register(): Boolean {
        val r = conn.call(
            DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, NAME_FLAGS),
        )[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    /** Handle [msg] if it is for the installer; false leaves it to the caller. */
    fun handle(msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL || msg.path != PATH) return false
        when (msg.member) {
            "Open" -> {
                val files = when (val first = msg.body.firstOrNull()) {
                    is String -> listOf(first)
                    is List<*> -> first.filterIsInstance<String>()
                    else -> {
                        conn.error(msg, "org.freedesktop.DBus.Error.InvalidArgs", "Open takes files")
                        return true
                    }
                }
                conn.reply(msg)
                if (files.isNotEmpty()) open(files)
            }
            "Activate", "ActivateAction" -> conn.reply(msg)
            else -> conn.error(msg, "org.freedesktop.DBus.Error.UnknownMethod", "no method ${msg.member}")
        }
        return true
    }

    companion object {
        const val NAME = "me.phie.tawc.ApkInstaller"
        private const val PATH = "/me/phie/tawc/ApkInstaller"
        private const val NAME_FLAGS = 2L or 4L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L

        /** Asks about [files] of the distro. Any thread. */
        fun ask(app: Context, distroId: String, rootfs: String, files: List<String>) {
            val binds = InstallationStore(app).load(distroId)?.externalBinds.orEmpty()
            val found = files.mapNotNull { f ->
                val path = if (f.startsWith("file://")) GuestFiles.percentDecode(f.removePrefix("file://")) else f
                path?.let { GuestPaths.resolve(File(rootfs), binds, it, lasting = false) }?.dir?.takeIf { it.isFile }
            }
            if (found.isEmpty()) {
                Handler(Looper.getMainLooper()).post { Toast.makeText(app, R.string.apk_no_file, Toast.LENGTH_LONG).show() }
                return
            }
            runCatching { Screens.start(app, InstallApkActivity.ofFiles(app, found).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Log.w("tawc", "install: no screen for it", it) }
        }
    }
}
