package me.phie.tawc.syncthing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import me.phie.tawc.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncthing's own foreground service and notification, apart from
 * TAWC's session one (notes/syncthing.md, "Notification"). Up exactly
 * while a Syncthing runs: the process then stays protected even with
 * nothing else of TAWC alive. `specialUse`, since `dataSync` gets only 6
 * hours a day from Android 15 on.
 *
 * Start and stop follow [me.phie.tawc.session.SessionService]: starts are
 * posted to the main thread, and the stop decision ([Syncthing.serviceStopIfIdle])
 * and `stopSelf` happen there with nothing in between, so no
 * `startForegroundService` is ever left unanswered.
 */
class SyncthingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stopped = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        Syncthing.serviceStarted(this)
        ensureChannel()
        goForeground()
        scope.launch {
            Syncthing.running.collect { list ->
                if (stopped) return@collect
                if (list.isEmpty()) stopIfIdle() else notifyNow()
            }
        }
        scope.launch {
            awake.collect { on ->
                if (stopped) return@collect
                if (on) acquireLock() else releaseLock()
                notifyNow()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopped) {
            // A start that reached this instance after it decided to go.
            stopped = false
            Syncthing.serviceStarted(this)
        }
        // Every startForegroundService must be answered.
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                awake.value = false
                Syncthing.stopAllAsync()
            }
            ACTION_WAKE -> awake.value = !awake.value
        }
        if (Syncthing.running.value.isEmpty()) stopIfIdle()
        // Not sticky: never started again by itself (notes/syncthing.md).
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Syncthing.serviceStopped(this)
        releaseLock()
        awake.value = false
        scope.cancel()
        super.onDestroy()
    }

    /** No suspension between the check and stopSelf: starts are posted to this thread. */
    private fun stopIfIdle() {
        if (stopped || !Syncthing.serviceStopIfIdle(this)) return
        stopped = true
        releaseLock()
        awake.value = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        // No timeout: the user asked for it, and it goes with the service.
        @Suppress("WakelockTimeout")
        lock.acquire()
    }

    private fun releaseLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    private fun notifyNow() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val labels = Syncthing.running.value.map { it.label }
        var text = if (labels.isEmpty()) "" else getString(R.string.syncthing_running_in, joinNames(labels))
        if (awake.value) text += " · " + getString(R.string.session_awake)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.syncthing_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_syncthing_notification)
            .setContentIntent(openPendingIntent())
            .setOngoing(true)
            .setGroup("syncthing")
            // Android 14+ lets the user swipe it away: any start puts it back.
            .setDeleteIntent(servicePendingIntent(3, ACTION_REPOST))
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_close),
                    getString(R.string.syncthing_notification_stop),
                    servicePendingIntent(1, ACTION_STOP),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_syncthing_notification),
                    getString(
                        if (awake.value) R.string.session_notification_release_wake
                        else R.string.session_notification_keep_awake,
                    ),
                    servicePendingIntent(2, ACTION_WAKE),
                ).build(),
            )
            .build()
    }

    /** "A", "A and B", "A, B and C". */
    private fun joinNames(names: List<String>): String =
        if (names.size == 1) names[0]
        else getString(R.string.syncthing_and, names.dropLast(1).joinToString(", "), names.last())

    private fun openPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, SyncthingActivity.intent(this, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun servicePendingIntent(requestCode: Int, action: String): PendingIntent = PendingIntent.getService(
        this, requestCode,
        Intent(this, SyncthingService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.syncthing_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.syncthing_channel_description)
                    setShowBadge(false)
                },
            )
        }
    }

    companion object {
        private const val TAG = "tawc"
        private const val NOTIFICATION_ID = 7
        private const val CHANNEL_ID = "tawc_syncthing"
        private const val ACTION_STOP = "me.phie.tawc.syncthing.STOP"
        private const val ACTION_WAKE = "me.phie.tawc.syncthing.WAKE"
        private const val ACTION_REPOST = "me.phie.tawc.syncthing.REPOST"
        private const val WAKE_LOCK_TAG = "tawc:syncthing"

        /** Keep awake, while this service lives; never remembered. */
        private val awake = MutableStateFlow(false)
        private val loggedStartFailure = AtomicBoolean(false)

        /** Hook [Syncthing] up to this service. `Application.onCreate`. */
        fun install(context: Context) {
            val app = context.applicationContext
            val main = Handler(Looper.getMainLooper())
            Syncthing.starter = {
                if (Looper.myLooper() == Looper.getMainLooper()) start(app) else main.post { start(app) }
            }
        }

        private fun start(app: Context) {
            // Gone again before we got here: nothing to protect.
            if (Syncthing.running.value.isEmpty()) return
            try {
                app.startForegroundService(Intent(app, SyncthingService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12+ refuses from the background; the next start retries.
                if (loggedStartFailure.compareAndSet(false, true)) {
                    Log.w(TAG, "syncthing service start refused: ${e.message}")
                }
            }
        }
    }
}
