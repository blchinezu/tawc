package me.phie.tawc.notify

import android.app.Activity
import android.os.Bundle
import kotlin.concurrent.thread

/**
 * Invisible trampoline behind every Linux notification's tap and
 * buttons, and a media player's tap (Android forbids starting activities from a notification's
 * broadcast). It stays up while [LinuxNotifications.handleTap] works:
 * a visible activity is what lets TAWC move the app's window task to
 * the front.
 */
class NotificationTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tap = LinuxNotifications.Tap.from(intent)
        val media = intent.takeIf { LinuxMedia.isTap(it) }
        if (tap == null && media == null) {
            finish()
            return
        }
        val app = applicationContext
        thread(name = "tawc-notification-tap", isDaemon = true) {
            try {
                if (tap != null) LinuxNotifications.handleTap(app, tap)
                if (media != null) LinuxMedia.handleTap(app, media)
            } finally {
                runOnUiThread { finish() }
            }
        }
    }
}
