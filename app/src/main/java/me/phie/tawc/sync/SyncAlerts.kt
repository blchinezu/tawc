package me.phie.tawc.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.pages.AnyPageActivity
import me.phie.tawc.pages.Route

/**
 * The "Sync" channel: questions before installs, and what the user should
 * know about. Running installs have the notification of every operation
 * ([me.phie.tawc.ops.OperationsNotificationCenter]).
 */
object SyncAlerts {
    private const val CHANNEL_ID = "tawc_sync"
    private const val QUESTION = 0x5b100000
    private const val PAUSED = 0x5b200000
    private const val FAILED = 0x5b300000
    private const val ROUTE = 0x5b400000
    private const val NODE = 0x5b500000

    private fun id(kind: Int, name: String) = kind or (name.hashCode() and 0xfffff)

    private fun show(context: Context, id: Int, title: String, text: String, open: Intent, action: Notification.Action? = null) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.sync_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val tap = PendingIntent.getActivity(
            context, id, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, CHANNEL_ID)
            .setGroup("sync")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .apply { action?.let { addAction(it) } }
            .build()
        runCatching { nm.notify(id, n) }
    }

    private fun cancel(context: Context, id: Int) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }

    fun question(context: Context, inst: Installation, q: SyncQuestion) {
        val label = DistroRegistry.displayLabel(inst)
        show(
            context, id(QUESTION, inst.id), context.getString(R.string.sync_ask_title, label),
            SyncAskActivity.text(context, q), SyncAskActivity.intent(context, inst.id),
        )
    }

    fun clearQuestion(context: Context, distro: String) = cancel(context, id(QUESTION, distro))

    fun paused(context: Context, inst: Installation, why: SyncStatus.Paused) = show(
        context, id(PAUSED, inst.id), context.getString(R.string.sync_paused_title, DistroRegistry.displayLabel(inst)),
        context.getString(why.text), AnyPageActivity.intent(context, Route(Route.Kind.SYNC, inst.id)),
    )

    fun clearPaused(context: Context, distro: String) = cancel(context, id(PAUSED, distro))

    fun failed(context: Context, inst: Installation, names: List<String>) = show(
        context, id(FAILED, inst.id), context.getString(R.string.sync_failed_title, DistroRegistry.displayLabel(inst)),
        names.joinToString(), AnyPageActivity.intent(context, Route(Route.Kind.SYNC, inst.id)),
    )

    fun routeEnded(context: Context, inst: Installation) {
        val label = DistroRegistry.displayLabel(inst)
        show(
            context, id(ROUTE, inst.id), context.getString(R.string.sync_route_ended_title, label),
            context.getString(R.string.sync_route_ended, label), AnyPageActivity.intent(context, Route(Route.Kind.NETWORKS)),
        )
    }

    fun clearRouteEnded(context: Context, distro: String) = cancel(context, id(ROUTE, distro))

    /** A network from another device that doesn't let this one in yet. */
    fun allowNode(context: Context, network: String, label: String, node: String) {
        val id = id(NODE, network)
        val copy = PendingIntent.getActivity(
            context, id xor 1, CopyTextActivity.intent(context, node), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        show(
            context, id, context.getString(R.string.sync_node_title, label), context.getString(R.string.sync_node_text, node),
            AnyPageActivity.intent(context, Route(Route.Kind.NETWORKS)),
            Notification.Action.Builder(null, context.getString(R.string.sync_node_copy), copy).build(),
        )
    }

    fun clearNode(context: Context, network: String) = cancel(context, id(NODE, network))

    fun clear(context: Context, distro: String) {
        for (kind in listOf(QUESTION, PAUSED, FAILED)) cancel(context, id(kind, distro))
    }
}
