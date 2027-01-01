package me.phie.tawc.folders

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.install.RootShell
import me.phie.tawc.launcher.X11InputMethod
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import java.io.File
import java.io.IOException

/**
 * Remote folders as disks in the sidebar of Files and of GTK's file dialogs:
 * gvfs asks volume monitors on the session bus, which a file of [install]
 * names (notes/remote-folders.md "The sidebar"). [now] gives the folders and
 * whether they are mounted; [mount] and [unmount] answer with what went
 * wrong, "" for a question the user declined, null if all is well.
 */
internal class FolderVolumes(
    private val conn: DBusConnection,
    private val now: () -> List<Shown>,
    private val mount: (id: String, done: (String?) -> Unit) -> Unit,
    private val unmount: (id: String, done: (String?) -> Unit) -> Unit,
) {
    data class Shown(val id: String, val name: String, val at: String, val mounted: Boolean)

    private var told = emptyList<Shown>()

    /** Own the name. False if something else holds it. */
    fun register(): Boolean {
        synchronized(this) { told = now() }
        val r = conn.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, NAME_FLAGS))[0] as Long
        return r == PRIMARY_OWNER || r == ALREADY_OWNER
    }

    /** Handle [msg] if it is for the sidebar; false leaves it to the caller. */
    fun handle(msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL || msg.path != PATH || (msg.iface != null && msg.iface != IFACE)) return false
        val id = (msg.body.getOrNull(0) as? String)?.drop(2).orEmpty()
        when (msg.member) {
            "IsSupported" -> conn.reply(msg, "b", listOf(true))
            "List" -> {
                update()
                val all = synchronized(this) { told }
                conn.reply(
                    msg, "a($DRIVE)a($VOLUME)a($MOUNT)",
                    listOf(emptyList<Any>(), all.mapIndexed { i, f -> volume(f, i) }, all.withIndex().filter { it.value.mounted }.map { mountOf(it.value, it.index) }),
                )
            }
            "VolumeMount" -> mount(id) { answer(msg, it) }
            "MountUnmount" -> unmount(id) { answer(msg, it) }
            // Only asked for what it doesn't offer.
            else -> conn.reply(msg)
        }
        return true
    }

    private fun answer(msg: DBusMessage, wrong: String?) {
        try {
            // Files goes there as soon as it has the answer.
            update()
            when {
                wrong == null -> conn.reply(msg)
                // The user knows already: Files says nothing (G_IO_ERROR_FAILED_HANDLED).
                wrong.isEmpty() -> conn.error(msg, "$ERROR.Code30", "declined")
                else -> conn.error(msg, "$ERROR.Code0", wrong)
            }
        } catch (e: Exception) {
            // The distro was closed meanwhile.
        }
    }

    /** Tells what changed since the last time. */
    fun update() = synchronized(this) {
        val before = told
        val after = now()
        if (after == before) return
        told = after
        for ((i, f) in before.withIndex()) {
            if (f.mounted && after.none { it.id == f.id && it.mounted }) signal("MountRemoved", mountOf(f, i), MOUNT)
            if (after.none { it.id == f.id }) signal("VolumeRemoved", volume(f.copy(mounted = false), i), VOLUME)
        }
        for ((i, f) in after.withIndex()) {
            val old = before.firstOrNull { it.id == f.id }
            if (old == null) signal("VolumeAdded", volume(f, i), VOLUME)
            if (f.mounted && old?.mounted != true) signal("MountAdded", mountOf(f, i), MOUNT)
            if (old != null && old != f) signal("VolumeChanged", volume(f, i), VOLUME)
        }
    }

    private fun signal(name: String, body: List<Any?>, type: String) =
        conn.signal(PATH, IFACE, name, "ss($type)", listOf(NAME, body[0], body))

    private fun volume(f: Shown, i: Int): List<Any?> = listOf(
        "v-${f.id}", f.name, ICON, SYMBOL, "", "", true, false, "", if (f.mounted) "m-${f.id}" else "", mapOf("class" to "network"), order(i), emptyMap<String, Any>(),
    )

    private fun mountOf(f: Shown, i: Int): List<Any?> = listOf(
        "m-${f.id}", f.name, ICON, SYMBOL, "", uri(f.at), true, "v-${f.id}", emptyList<String>(), order(i), emptyMap<String, Any>(),
    )

    private fun order(i: Int) = "tawc-%02d".format(i)

    companion object {
        const val NAME = "me.phie.tawc.RemoteFolders"
        private const val PATH = "/org/gtk/Private/RemoteVolumeMonitor"
        private const val IFACE = "org.gtk.Private.RemoteVolumeMonitor"
        private const val DRIVE = "ssssbbbbbbbbuasa{ss}sa{sv}"
        private const val VOLUME = "ssssssbbssa{ss}sa{sv}"
        private const val MOUNT = "ssssssbsassa{sv}"
        private const val ICON = ". GThemedIcon folder-remote"
        private const val SYMBOL = ". GThemedIcon folder-remote-symbolic"
        /** How GLib passes the errors of GIO on. */
        private const val ERROR = "org.gtk.GDBus.UnmappedGError.Quark._g_2dio_2derror_2dquark"
        private const val NAME_FLAGS = 2L or 4L
        private const val PRIMARY_OWNER = 1L
        private const val ALREADY_OWNER = 4L

        private const val MONITORS = "/usr/share/gvfs/remote-volume-monitors"
        private const val FILE = "tawc.monitor"
        private val CONTENT = """
            |[RemoteVolumeMonitor]
            |Name=TawcRemoteFolders
            |DBusName=$NAME
            |IsNative=false
            |""".trimMargin()

        internal fun uri(path: String): String = "file://" + path.toByteArray().joinToString("") { b ->
            val c = (b.toInt() and 0xff).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "/-_.~") c.toString() else "%%%02X".format(c.code)
        }

        /** Tells gvfs in [rootfs] about it, if the distro has such folders; programs read that when they start. */
        fun install(context: Context, installId: String, rootfs: File) {
            try {
                val dir = RootShell.resolveInRootfs(rootfs, MONITORS)?.takeIf { it.isDirectory } ?: return
                val file = File(dir, FILE)
                if (FolderStore(context).load(installId).isEmpty()) {
                    if (file.exists()) file.delete()
                } else {
                    X11InputMethod.replace(file, CONTENT.toByteArray()) { file.isFile && file.readText() == CONTENT }
                }
            } catch (e: IOException) {
                Log.w("tawc", "folders: $e")
            }
        }

        /** On the session bus [conn] of [installId]; the other value ends it. */
        fun on(app: Context, installId: String, conn: DBusConnection): Pair<FolderVolumes, () -> Unit> {
            val store = FolderStore(app)
            fun folder(id: String) = store.load(installId).firstOrNull { it.id == id }
            val volumes = FolderVolumes(
                conn,
                now = {
                    store.load(installId).sortedWith(RemoteFolder.BY_NAME).map { f ->
                        val phase = Folders.stateOf(installId, f.id).phase
                        Shown(f.id, f.name, f.at, phase == Folders.Phase.MOUNTED || phase == Folders.Phase.EJECTING)
                    }
                },
                mount = { id, done ->
                    val f = folder(id)
                    if (f == null) done(app.getString(R.string.folders_gone))
                    else Handler(Looper.getMainLooper()).post { Folders.mountAsking(app, installId, f, done) }
                },
                unmount = { id, done -> Folders.eject(installId, id) { done(Folders.textOf(app, installId, id, it)) } },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            return volumes to { scope.cancel() }.also {
                scope.launch { combine(FolderStore.changed, Folders.states) { _, _ -> }.collect { runCatching { volumes.update() } } }
            }
        }
    }
}
