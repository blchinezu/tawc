package me.phie.tawc.notify

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import me.phie.tawc.AppPaths
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.IconLoader
import me.phie.tawc.launcher.LauncherEntry
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Linux notifications as Android ones (notes/notifications.md). One
 * channel per Linux app (by `desktop-entry`, else app name), all in a
 * "Linux apps" group, high importance so they pop up.
 *
 * A notification is tagged `linux:<distro>:<bus run>` with the D-Bus id
 * as its Android id. When its bus goes (the distro stopped) it is
 * removed, unless the "keep" setting is on; a tap on one whose program
 * is gone starts the app again.
 */
internal object LinuxNotifications {
    private const val TAG = "tawc"
    const val GROUP = "linux_apps"
    private const val CHANNEL_PREFIX = "linux_app_"
    private const val TAG_PREFIX = "linux:"
    private const val ICON_PX = 192
    /** How long the app gets to raise its own window with the token. */
    private const val RAISE_GRACE_MS = 1_000L

    private lateinit var app: Context
    private val labels = ConcurrentHashMap<String, String>()
    /** (distro, desktop entry or app name) -> launcher icon path, "" for none. */
    private val entryIcons = ConcurrentHashMap<String, String>()

    /** What a notification's intents carry. */
    data class Ref(val distroId: String, val generation: Long, val id: Long) {
        val tag: String get() = "$TAG_PREFIX$distroId:$generation"
        val androidId: Int get() = id.toInt()
    }

    fun init(context: Context) {
        app = context.applicationContext
        // No bus survives the app process: whatever is left is orphaned.
        if (!Settings.keepLinuxNotifications || !Settings.linuxNotifications) cancelWhere { true }
    }

    fun sinkFor(distroId: String, generation: Long) = object : NotificationServer.Sink {
        override fun show(n: LinuxNotification) = post(Ref(distroId, generation, n.id), n)
        override fun withdraw(id: Long) = cancel(Ref(distroId, generation, id))
    }

    /** [distroId]'s bus run [generation] ended: its programs can't take a tap. */
    fun busGone(distroId: String, generation: Long) {
        if (!::app.isInitialized) return
        if (Settings.keepLinuxNotifications && Settings.linuxNotifications) return
        val tag = "$TAG_PREFIX$distroId:$generation"
        cancelWhere { it == tag }
    }

    /** The keep setting was turned off: drop what only it kept. */
    fun dropOrphans() = cancelWhere { tag ->
        val (distroId, generation) = parseTag(tag) ?: return@cancelWhere true
        !SessionBus.isRunning(distroId, generation)
    }

    fun cancelAll() = cancelWhere { true }

    /** [distroId] is being uninstalled. */
    fun forgetDistro(distroId: String) = cancelWhere { it.startsWith("$TAG_PREFIX$distroId:") }

    fun cancel(ref: Ref) {
        if (!::app.isInitialized) return
        app.getSystemService(NotificationManager::class.java)?.cancel(ref.tag, ref.androidId)
    }

    private fun cancelWhere(match: (String) -> Boolean) {
        if (!::app.isInitialized) return
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val active = runCatching { nm.activeNotifications }.getOrNull() ?: return
        for (sbn in active) {
            val tag = sbn.tag ?: continue
            if (tag.startsWith(TAG_PREFIX) && match(tag)) nm.cancel(tag, sbn.id)
        }
    }

    private fun parseTag(tag: String): Pair<String, Long>? {
        val rest = tag.removePrefix(TAG_PREFIX)
        val i = rest.lastIndexOf(':')
        if (i <= 0) return null
        return rest.substring(0, i) to (rest.substring(i + 1).toLongOrNull() ?: return null)
    }

    // --- Posting ------------------------------------------------------------

    private fun post(ref: Ref, n: LinuxNotification) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val appLabel = n.appName.ifEmpty { n.desktopEntry }.ifEmpty { app.getString(R.string.linux_notif_unknown_app) }
        val channel = channelFor(nm, n, appLabel)
        val b = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_linux_logo)
            // Without a group Android bundles it with TAWC's others, and a tap
            // on that bundle opens TAWC (notes/notifications.md "Groups").
            .setGroup("$TAG_PREFIX${ref.distroId}:$channel")
            .setContentTitle(n.summary.ifEmpty { appLabel })
            .setSubText(subText(ref.distroId, appLabel))
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(n.replaced)
            .setSilent(n.silent || n.urgency == 0)
            .setContentIntent(tapIntent(ref, n, NotificationServer.DEFAULT_ACTION, 0))
            .setDeleteIntent(dismissIntent(ref))
        if (n.body.isNotEmpty()) {
            b.setContentText(n.body)
            b.setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
        }
        largeIcon(ref.distroId, n)?.let { b.setLargeIcon(it) }
        // Android shows three buttons at most.
        n.buttons.take(3).forEachIndexed { i, (key, label) ->
            b.addAction(0, label, tapIntent(ref, n, key, i + 1))
        }
        try {
            nm.notify(ref.tag, ref.androidId, b.build())
        } catch (t: Throwable) {
            Log.w(TAG, "notifications: posting failed", t)
        }
    }

    private fun channelFor(nm: NotificationManager, n: LinuxNotification, label: String): String {
        val key = n.desktopEntry.ifEmpty { n.appName }.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "_").take(64).ifEmpty { "unknown" }
        val id = CHANNEL_PREFIX + key
        if (nm.getNotificationChannel(id) == null) {
            nm.createNotificationChannelGroup(NotificationChannelGroup(GROUP, app.getString(R.string.linux_notif_group)))
            nm.createNotificationChannel(
                NotificationChannel(id, label, NotificationManager.IMPORTANCE_HIGH).apply { group = GROUP },
            )
        }
        return id
    }

    /** The app's name, plus the distro's when there is more than one. */
    fun subText(distroId: String, appLabel: String): String {
        val store = InstallationStore(app)
        if (store.list().size < 2) return appLabel
        val distro = labels.getOrPut(distroId) {
            store.load(distroId)?.let { DistroRegistry.displayLabel(it) } ?: distroId
        }
        return app.getString(R.string.linux_notif_subtext, appLabel, distro)
    }

    /** The notification's own image, else the app's launcher icon. */
    private fun largeIcon(distroId: String, n: LinuxNotification): Bitmap? {
        n.image?.let { img ->
            val argb = img.toArgb() ?: return@let
            return runCatching { Bitmap.createBitmap(argb, img.width, img.height, Bitmap.Config.ARGB_8888) }.getOrNull()
        }
        val rootfs = InstallationStore(app).rootfsDir(distroId)
        n.imagePath?.let { guest ->
            val host = GuestFiles.hostPath(rootfs, AppPaths.from(app).shareDir, guest) ?: return@let
            IconLoader.decode(host.path, ICON_PX)?.let { return it }
        }
        return appIcon(distroId, n.desktopEntry.ifEmpty { n.appName.lowercase() })
    }

    /** The launcher icon of the app [key]: its desktop entry or lower case name. */
    fun appIcon(distroId: String, key: String): Bitmap? {
        if (key.isEmpty()) return null
        val path = entryIcons.getOrPut("$distroId/$key") {
            runCatching {
                InstallationStore(app).load(distroId)?.let { LauncherEntry.find(app, it, key)?.iconPath }
            }.getOrNull().orEmpty()
        }
        return if (path.isEmpty()) null else IconLoader.decode(path, ICON_PX)
    }

    private fun refUri(ref: Ref, index: Int): Uri =
        Uri.parse("tawc-notification://${ref.distroId}/${ref.generation}/${ref.id}/$index")

    private fun tapIntent(ref: Ref, n: LinuxNotification, action: String, index: Int): PendingIntent {
        val intent = Intent(app, NotificationTapActivity::class.java)
            .setData(refUri(ref, index))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_DISTRO, ref.distroId)
            .putExtra(EXTRA_GENERATION, ref.generation)
            .putExtra(EXTRA_ID, ref.id)
            .putExtra(EXTRA_ACTION, action)
            .putExtra(EXTRA_DESKTOP_ENTRY, n.desktopEntry)
            .putExtra(EXTRA_APP_NAME, n.appName)
        return PendingIntent.getActivity(
            app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun dismissIntent(ref: Ref): PendingIntent {
        val intent = Intent(app, NotificationDismissReceiver::class.java)
            .setData(refUri(ref, -1))
            .putExtra(EXTRA_DISTRO, ref.distroId)
            .putExtra(EXTRA_GENERATION, ref.generation)
            .putExtra(EXTRA_ID, ref.id)
        return PendingIntent.getBroadcast(
            app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    // --- Taps and dismissals ----------------------------------------------

    data class Tap(
        val ref: Ref,
        val action: String,
        val desktopEntry: String,
        val appName: String,
    ) {
        companion object {
            fun from(intent: Intent?): Tap? {
                intent ?: return null
                val distroId = intent.getStringExtra(EXTRA_DISTRO) ?: return null
                if (!Installation.isValidId(distroId)) return null
                return Tap(
                    Ref(distroId, intent.getLongExtra(EXTRA_GENERATION, 0), intent.getLongExtra(EXTRA_ID, 0)),
                    intent.getStringExtra(EXTRA_ACTION) ?: NotificationServer.DEFAULT_ACTION,
                    intent.getStringExtra(EXTRA_DESKTOP_ENTRY).orEmpty(),
                    intent.getStringExtra(EXTRA_APP_NAME).orEmpty(),
                )
            }
        }
    }

    /**
     * The user tapped [tap]. If its program still runs: hand it an
     * activation token and the action, give it a moment to raise its
     * window, then front the sender's window ourselves if it didn't.
     * Otherwise start the app again. Blocking; the tap's (visible)
     * activity calls it off the main thread and stays up meanwhile,
     * since Android lets only a visible app move tasks to the front.
     */
    fun handleTap(context: Context, tap: Tap) {
        cancel(tap.ref)
        val server = SessionBus.server(tap.ref.distroId, tap.ref.generation)
        if (server != null && server.isLive(tap.ref.id)) {
            val pid = server.pidOf(tap.ref.id)
            val token = runCatching { NativeBridge.nativeNotificationToken(pid) }.getOrNull()
            me.phie.tawc.battery.AppPower.wake(pid)
            val delivered = server.invoke(tap.ref.id, tap.action, token)
            if (token != null) {
                if (delivered) Thread.sleep(RAISE_GRACE_MS)
                runCatching { NativeBridge.nativeNotificationFallback(token) }
                // Let the move to the front land while we're still visible.
                Thread.sleep(300)
            }
            return
        }
        relaunch(context, tap)
    }

    private fun relaunch(context: Context, tap: Tap) {
        val inst = InstallationStore(context).load(tap.ref.distroId)
            ?.takeIf { it.state == Installation.State.READY }
        val entry = inst?.let {
            listOf(tap.desktopEntry, tap.appName.lowercase()).filter { k -> k.isNotEmpty() }.distinct()
                .firstNotNullOfOrNull { k -> runCatching { LauncherEntry.find(context, it, k) }.getOrNull() }
        }
        if (inst != null && entry != null) {
            EntryLauncher.launch(context.applicationContext, inst, entry)
            return
        }
        context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let { me.phie.tawc.Screens.start(context, it) }
    }

    /** The user swiped it away. */
    fun handleDismiss(intent: Intent?) {
        val tap = Tap.from(intent) ?: return
        SessionBus.server(tap.ref.distroId, tap.ref.generation)?.dismissed(tap.ref.id)
    }

    private const val EXTRA_DISTRO = "distro"
    private const val EXTRA_GENERATION = "generation"
    private const val EXTRA_ID = "id"
    private const val EXTRA_ACTION = "action"
    private const val EXTRA_DESKTOP_ENTRY = "desktopEntry"
    private const val EXTRA_APP_NAME = "appName"
}

/** Guest paths of notification images, mapped to files the app can read. */
internal object GuestFiles {
    private const val SHARE = "/usr/share/tawc/"

    /**
     * Host file for [guest] (a path or `file://` URI) in [rootfs], or
     * null if it leaves the rootfs (or TAWC's share dir) or isn't a file.
     */
    fun hostPath(rootfs: File, shareDir: File, guest: String): File? {
        var path = guest
        if (path.startsWith("file://")) path = percentDecode(path.removePrefix("file://")) ?: return null
        if (!path.startsWith("/")) return null
        val (base, rel) = if (path.startsWith(SHARE)) shareDir to path.removePrefix(SHARE) else rootfs to path.removePrefix("/")
        return confine(base, rel)
    }

    /** `%XX` escapes of a URI path, as UTF-8. */
    internal fun percentDecode(s: String): String? {
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 2 >= s.length) return null
                out.write(s.substring(i + 1, i + 3).toIntOrNull(16) ?: return null)
                i += 3
            } else {
                out.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return out.toString("UTF-8")
    }

    internal fun confine(base: File, rel: String): File? {
        val root = runCatching { base.canonicalFile }.getOrNull() ?: return null
        val f = runCatching { File(root, rel).canonicalFile }.getOrNull() ?: return null
        if (!f.path.startsWith(root.path + File.separator)) return null
        return f.takeIf { it.isFile }
    }
}
