package me.phie.tawc.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlin.concurrent.thread

/** A Linux notification was swiped away: tell the app that sent it. */
class NotificationDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        thread(name = "tawc-notification-dismiss", isDaemon = true) {
            try {
                LinuxNotifications.handleDismiss(intent)
            } finally {
                pending.finish()
            }
        }
    }
}
