package me.phie.tawc.share

import android.Manifest
import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import me.phie.tawc.Settings

/**
 * The foreground service Android wants while the screen is captured
 * ([ScreenCapture]). It also carries the microphone and camera types, as
 * far as Linux apps may use those: to show another app the user leaves
 * TAWC, and without them Android would then silence the call the screen is
 * shared in.
 *
 * Started by [ShareWindowActivity] with Android's answer, while it is
 * visible; [ScreenShares] stops it when the capture is over.
 */
class ShareScreenService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestId = intent?.getIntExtra(EXTRA_REQUEST, 0) ?: 0
        val consent = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_CONSENT, Intent::class.java) }
        val projection = try {
            val notification = ScreenShares.screenNotification(requestId)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, SCREEN or callTypes())
            } catch (e: SecurityException) {
                // TAWC isn't visible enough for those: the screen alone.
                Log.w(TAG, "share: no microphone or camera in the background", e)
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, SCREEN)
            }
            consent?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, it) }
        } catch (t: Throwable) {
            Log.w(TAG, "share: no screen capture", t)
            null
        }
        if (projection == null || !ScreenShares.chooseScreen(requestId, projection)) {
            projection?.stop()
            ScreenShares.choose(requestId, null)
            ScreenShares.stopServiceIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun callTypes(): Int {
        var types = 0
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return types
        if (Settings.micEnabled && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (Settings.cameraEnabled && checkSelfPermission(Manifest.permission.CAMERA) == PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return types
    }

    companion object {
        private const val TAG = "tawc"
        private const val NOTIFICATION_ID = 2
        private const val SCREEN = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        private const val EXTRA_REQUEST = "request"
        private const val EXTRA_CONSENT = "consent"

        internal fun start(context: Context, requestId: Int, consent: Intent) {
            context.startForegroundService(
                Intent(context, ShareScreenService::class.java)
                    .putExtra(EXTRA_REQUEST, requestId)
                    .putExtra(EXTRA_CONSENT, consent),
            )
        }

        internal fun stop(context: Context) {
            context.stopService(Intent(context, ShareScreenService::class.java))
        }
    }
}
