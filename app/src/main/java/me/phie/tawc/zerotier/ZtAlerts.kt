package me.phie.tawc.zerotier

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import me.phie.tawc.R
import me.phie.tawc.pages.AnyPageActivity
import me.phie.tawc.pages.Route

/**
 * The "ZeroTier alerts" channel: events worth a heads-up, separate from
 * the persistent session notification so sound and vibration can be set
 * for them alone. Each alert clears itself once its problem is gone.
 */
object ZtAlerts {
    private const val CHANNEL_ID = "tawc_zerotier_alerts"
    const val ID_REVOKED = 0x5a01

    /** One alert per route-all network whose exit node went quiet. */
    fun exitId(networkId: String) = 0x5a100000 or (networkId.hashCode() and 0xfffff)

    /** One alert per distro shut down. */
    fun shutdownId(distroId: String) = 0x5a200000 or (distroId.hashCode() and 0xfffff)

    fun show(context: Context, id: Int, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.zt_alerts_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            context,
            id,
            AnyPageActivity.intent(context, Route(Route.Kind.NETWORKS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL_ID)
            .setGroup("zerotier")
            .setContentTitle(context.getString(R.string.zt_alerts_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(id, n) }
    }

    fun clear(context: Context, id: Int) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }
}
