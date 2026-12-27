package me.phie.tawc.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import me.phie.tawc.AppPaths
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.launcher.LaunchErrorActivity
import me.phie.tawc.notify.ScreenCastPortal
import me.phie.tawc.notify.ScreenShare
import me.phie.tawc.notify.ScreenShareSource
import me.phie.tawc.notify.ScreenShareSource.Answer
import me.phie.tawc.tasks.GuestServices
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Windows and the Android screen shared with Linux apps
 * (notes/screen-sharing.md). An app asks through
 * [me.phie.tawc.notify.ScreenCastPortal]; the user picks in
 * [ShareWindowActivity]; the pictures then come from the compositor, which
 * draws the window, or from [ScreenCapture], and go to `tawc-share`, a
 * program in the app's distro that turns them into a PipeWire stream. A
 * notification says what is shared and stops it.
 */
internal object ScreenShares {
    private const val TAG = "tawc"
    private const val CHANNEL_ID = "tawc_share"
    private const val NOTIFICATION_TAG = "screen_share"
    /** Stands for the screen share where a window's token would be. */
    private const val SCREEN = -1
    private const val HELPER = "screenshare/tawc-share"
    private const val GUEST_DIR = "/usr/share/tawc"
    private const val PIPEWIRE_SOCKET = "tmp/pipewire-0"
    /** How long `tawc-share` gets to come up, and to leave. */
    private const val START_MS = 10_000L
    private const val STOP_MS = 2_000L
    private const val RESUME_MS = 3_000L
    /** Android shows no picker for an app that asks while TAWC is in the background. */
    private const val PICKER_MS = 5_000L

    private lateinit var app: Context
    private val executor = Executors.newScheduledThreadPool(1) { r ->
        Thread(r, "tawc-share").apply { isDaemon = true }
    }
    private val ids = AtomicInteger()
    /** Waiting for the user's choice, by request id. */
    private val requests = ConcurrentHashMap<Int, Request>()
    /** Running, by token (the request's id). */
    private val shares = ConcurrentHashMap<Int, Share>()
    /** The running screen capture. Android allows one at a time. */
    @Volatile private var capture: ScreenCapture? = null

    val active: Boolean get() = shares.isNotEmpty()

    fun init(context: Context) {
        app = context.applicationContext
        // No share survives the app process.
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            for (n in nm.activeNotifications) if (n.tag == NOTIFICATION_TAG) nm.cancel(n.tag, n.id)
        }
    }

    fun forDistro(distroId: String, rootfs: String) = object : ScreenShareSource {
        override fun ask(
            pid: Int,
            types: Long,
            key: String?,
            answer: (Answer) -> Unit,
            ended: () -> Unit,
        ): ScreenShareSource.Pending {
            val request = Request(ids.incrementAndGet(), distroId, rootfs, requesterName(pid), types, answer, ended)
            val screen = capture?.takeIf { it.key == key }
            when {
                screen != null -> request.chosen(Source.Screen(screen))
                key != null && NativeBridge.openWindows().any { it.activityId == key } ->
                    request.chosen(Source.Window(key))
                else -> request.open()
            }
            return request
        }
    }

    /** A question for [ShareWindowActivity]. */
    class Question(val requester: String, val screen: Boolean, val windows: Boolean)

    /** What the picker is asked, if it still matters. */
    fun question(requestId: Int): Question? = requests[requestId]?.run {
        shown = true
        Question(
            requester,
            screen = types and ScreenCastPortal.SOURCE_SCREEN != 0L,
            windows = types and ScreenCastPortal.SOURCE_WINDOW != 0L,
        )
    }

    /** The user's choice: a window's activity id, or null for nothing. */
    fun choose(requestId: Int, activityId: String?) {
        requests.remove(requestId)?.chosen(activityId?.let { Source.Window(it) })
    }

    /** The user chose the Android screen and Android agreed. False if
     *  nobody waits for it any more. Called by [ShareScreenService]. */
    fun chooseScreen(requestId: Int, projection: MediaProjection): Boolean {
        val request = requests.remove(requestId) ?: return false
        val new = ScreenCapture(app, "screen:$requestId", projection, ::captureEnded)
        val old = capture
        capture = new
        old?.stop()
        request.chosen(Source.Screen(new))
        return true
    }

    private fun captureEnded(ended: ScreenCapture) {
        for (share in shares.values) if ((share.source as? Source.Screen)?.capture === ended) share.stop()
        if (capture === ended) capture = null
        stopServiceIfIdle()
    }

    fun stopServiceIfIdle() {
        if (capture == null) ShareScreenService.stop(app)
    }

    /** From a notification: a window's [token], or [SCREEN]. */
    private fun stopFromNotification(token: Int) {
        if (token == SCREEN) capture?.stop() else shares[token]?.stop()
    }

    private sealed class Source(val type: Long, val key: String) {
        class Window(val activityId: String) : Source(ScreenCastPortal.SOURCE_WINDOW, activityId)
        class Screen(val capture: ScreenCapture) : Source(ScreenCastPortal.SOURCE_SCREEN, capture.key)
    }

    private class Request(
        val id: Int,
        val distroId: String,
        val rootfs: String,
        val requester: String,
        val types: Long,
        private val answer: (Answer) -> Unit,
        private val ended: () -> Unit,
    ) : ScreenShareSource.Pending {
        /** The picker is up. */
        @Volatile var shown = false

        fun open() {
            if (!File(rootfs, PIPEWIRE_SOCKET).exists()) {
                Log.i(TAG, "share: no PipeWire runs in $distroId")
                val title = app.getString(R.string.share_failed_title)
                runCatching { LaunchErrorActivity.start(app, title, app.getString(R.string.share_no_pipewire)) }
                answer(Answer.Failed)
                return
            }
            requests[id] = this
            runCatching { me.phie.tawc.Screens.start(app, ShareWindowActivity.intent(app, id)) }.onFailure {
                Log.w(TAG, "share: no picker", it)
                if (requests.remove(id) != null) answer(Answer.Failed)
            }
            executor.schedule({
                if (!shown && requests.remove(id) != null) {
                    Log.i(TAG, "share: $requester asked in the background")
                    answer(Answer.Failed)
                }
            }, PICKER_MS, TimeUnit.MILLISECONDS)
        }

        override fun cancel() {
            requests.remove(id)
            ShareWindowActivity.dismiss(id)
        }

        fun chosen(source: Source?) {
            if (source == null) {
                answer(Answer.Cancelled)
                return
            }
            executor.execute {
                val share = Share(id, this, source, ended)
                val ok = try {
                    share.start()
                } catch (t: Throwable) {
                    Log.w(TAG, "share: start failed", t)
                    false
                }
                if (ok) {
                    answer(Answer.Shared(share))
                } else {
                    share.stop()
                    val title = app.getString(R.string.share_failed_title)
                    runCatching { LaunchErrorActivity.start(app, title, app.getString(R.string.share_failed)) }
                    answer(Answer.Failed)
                }
            }
        }
    }

    private class Share(
        private val token: Int,
        private val request: Request,
        val source: Source,
        private val ended: () -> Unit,
    ) : ScreenShare {
        override val sourceType get() = source.type
        override val key get() = source.key
        @Volatile override var node = 0L
            private set
        override var width = 0
            private set
        override var height = 0
            private set
        private var proc: Process? = null
        private val stopping = AtomicBoolean(false)

        /** True once the stream exists. */
        fun start(): Boolean {
            val store = InstallationStore(app)
            val inst = store.load(request.distroId) ?: return false
            val method = InstallationMethod.forKey(app, inst.method) ?: return false
            val dir = AppPaths.from(app).shareDir
            installHelper(File(dir, HELPER))
            val size = when (source) {
                is Source.Window -> NativeBridge.nativeStartShare(token, source.activityId, 0, 0)
                is Source.Screen -> source.capture.run {
                    open()
                    NativeBridge.nativeStartShare(token, "", width, height)
                }
            }
            if (size == 0L) return false
            width = (size ushr 32).toInt()
            height = size.toInt()
            shares[token] = this
            me.phie.tawc.battery.AppPower.useChanged()
            val p = method.startInside(
                request.rootfs, "exec $GUEST_DIR/$HELPER $GUEST_DIR/share.sock $token",
            )
            proc = p
            runCatching { p.outputStream.close() }
            val pid = MethodRunHelper.pidOf(p)
            GuestServices.add(pid)
            val up = java.util.concurrent.CountDownLatch(1)
            for (stream in listOf(p.inputStream, p.errorStream)) thread(name = "tawc-share-log", isDaemon = true) {
                runCatching {
                    stream.bufferedReader().forEachLine { line ->
                        val n = line.removePrefix("node ").toLongOrNull()
                        if (n == null) {
                            Log.i(TAG, "share: $line")
                        } else {
                            node = n
                            up.countDown()
                        }
                    }
                }
                up.countDown()
            }
            thread(name = "tawc-share-wait", isDaemon = true) {
                runCatching { p.waitFor() }
                GuestServices.remove(pid)
                over()
            }
            up.await(START_MS, TimeUnit.MILLISECONDS)
            if (node == 0L || !p.isAlive) return false
            when (source) {
                is Source.Window -> notifyWindow(token, request.requester, source.activityId)
                // Its notification is the service's.
                is Source.Screen -> source.capture.attach(token)
            }
            return true
        }

        override fun openPipeWire(): ScreenShare.Remote {
            val fd = NativeBridge.nativeOpenShareRemote(token)
            if (fd < 0) throw IOException("tawc-share has none")
            val owned = ParcelFileDescriptor.adoptFd(fd)
            return ScreenShare.Remote(owned.fileDescriptor) { runCatching { owned.close() } }
        }

        /** Ends with the compositor closing the stream's socket: `tawc-share`
         *  exits and [over] does the rest. */
        override fun stop(mayResume: Boolean) {
            if (!stopping.compareAndSet(false, true)) return
            if (source is Source.Screen) {
                // A second consent dialog for what the user just agreed to
                // would be one too many, so the capture waits a little. Not
                // for all of GRACE_MS: Firefox never comes back for it, and
                // Android says that the screen is recorded all the while.
                source.capture.detach(token, if (mayResume) RESUME_MS else 0)
            }
            NativeBridge.nativeStopShare(token)
            val p = proc ?: return over()
            executor.schedule({ if (p.isAlive) p.destroyForcibly() }, STOP_MS, TimeUnit.MILLISECONDS)
        }

        private fun over() {
            if (shares.remove(token) == null) return
            me.phie.tawc.battery.AppPower.useChanged()
            stop()
            app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_TAG, token)
            ended()
        }
    }

    /** The helper rides in the APK; a running copy is replaced, not overwritten. */
    private fun installHelper(dest: File) {
        val abi = android.os.Build.SUPPORTED_ABIS.first()
        val bytes = app.assets.open("screenshare/$abi/tawc-share").use { it.readBytes() }
        if (dest.isFile && dest.canExecute() && dest.readBytes().contentEquals(bytes)) return
        dest.parentFile?.mkdirs()
        val fresh = File(dest.path + ".new")
        fresh.writeBytes(bytes)
        fresh.setExecutable(true, false)
        if (!fresh.renameTo(dest)) throw IOException("cannot write $dest")
    }

    /** The app behind [pid], as its window calls it. */
    private fun requesterName(pid: Int): String {
        val program = runCatching { File("/proc/$pid/comm").readText().trim() }.getOrDefault("")
        return requesterName(program, NativeBridge.openWindows()) ?: app.getString(R.string.linux_notif_unknown_app)
    }

    /** [windows] is most recently focused first. Null: no idea. */
    internal fun requesterName(program: String, windows: List<OpenWindow>): String? {
        if (program.isEmpty()) return null
        val window = windows.firstOrNull { w ->
            listOf(w.desktopId, w.appId, w.desktopName).any { it.contains(program, ignoreCase = true) }
        }
        return window?.desktopName?.ifEmpty { null } ?: program
    }

    fun label(window: OpenWindow): String =
        window.title.ifBlank { window.desktopName.ifBlank { window.appId.ifBlank { app.getString(R.string.share_untitled) } } }

    private fun notifyWindow(token: Int, requester: String, activityId: String) {
        val window = NativeBridge.openWindows().firstOrNull { it.activityId == activityId }
        val title = app.getString(R.string.share_notification_title, requester)
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_TAG, token, notification(token, title, window?.let { label(it) })) }
    }

    /** [ShareScreenService]'s notification. */
    fun screenNotification(requestId: Int): Notification {
        val requester = requests[requestId]?.requester ?: app.getString(R.string.linux_notif_unknown_app)
        return notification(SCREEN, app.getString(R.string.share_notification_screen, requester), null)
    }

    private fun notification(token: Int, title: String, text: String?): Notification {
        app.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            // Above the silent notifications, but without a sound.
            NotificationChannel(CHANNEL_ID, app.getString(R.string.share_channel), NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    setShowBadge(false)
                    setSound(null, null)
                },
        )
        val stop = PendingIntent.getBroadcast(
            app, token,
            Intent(app, StopReceiver::class.java).putExtra(StopReceiver.EXTRA_TOKEN, token),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_linux_logo)
            .setContentTitle(title)
            .setContentText(text)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setShowWhen(false)
            // Its own group, or Android tucks it away under "TAWC running".
            .setGroup(NOTIFICATION_TAG)
            .addAction(0, app.getString(R.string.share_stop), stop)
            .build()
    }

    /** The notification's "Stop sharing". */
    class StopReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            stopFromNotification(intent.getIntExtra(EXTRA_TOKEN, 0))
        }

        companion object {
            const val EXTRA_TOKEN = "token"
        }
    }
}
