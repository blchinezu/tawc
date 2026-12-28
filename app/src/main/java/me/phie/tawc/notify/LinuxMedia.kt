package me.phie.tawc.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.R
import me.phie.tawc.battery.AppPower
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.IconLoader

/**
 * What Linux programs play, as Android media players: a notification with
 * the title, the artwork and the controls, which also reach the lock
 * screen, headset buttons and a watch (notes/notifications.md "Media
 * controls"). One [MediaSession] per program, from its first playing until
 * it stops.
 */
internal object LinuxMedia {
    private const val TAG = "tawc"
    private const val CHANNEL = "linux_media"
    private const val TAG_PREFIX = "media:"
    private const val ART_PX = 512
    private const val PLAY = "play"
    private const val PAUSE = "pause"
    private const val NEXT = "next"
    private const val PREVIOUS = "previous"
    private const val DISMISS = "dismiss"
    private const val EXTRA_KEY = "media"
    private const val EXTRA_ACTION = "action"

    private class Shown(
        val key: String,
        val distroId: String,
        val session: MediaSession,
        val from: MediaPlayers,
        @Volatile var player: LinuxPlayer,
    ) {
        /** The artwork, null while there is none or it can't be read. */
        var art: Bitmap? = null
        var posted: LinuxPlayer? = null
    }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    /** By notification tag. */
    private val shown = HashMap<String, Shown>()

    fun init(context: Context) {
        app = context.applicationContext
        // Left by an earlier process: nothing answers their buttons.
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.activeNotifications }.getOrNull()
            ?.filter { it.tag?.startsWith(TAG_PREFIX) == true }
            ?.forEach { nm.cancel(it.tag, it.id) }
    }

    fun sinkFor(distroId: String, generation: Long) = object : MediaPlayers.Sink {
        private fun key(owner: String) = "$TAG_PREFIX$distroId:$generation:$owner"

        override fun show(player: LinuxPlayer, from: MediaPlayers) = update(key(player.owner), distroId, player, from)

        override fun gone(owner: String) = end(key(owner))
    }

    private fun update(key: String, distroId: String, player: LinuxPlayer, from: MediaPlayers) {
        val s = synchronized(shown) {
            shown.getOrPut(key) { Shown(key, distroId, MediaSession(app, "tawc"), from, player).also(::open) }
        }
        val before = s.posted
        s.player = player
        s.session.setPlaybackState(stateOf(player))
        // Only the position is new.
        if (before != null && before.copy(positionMs = 0, positionAtMs = 0) == player.copy(positionMs = 0, positionAtMs = 0)) return
        if (before == null || before.art != player.art || s.art == null) s.art = artOf(distroId, player)
        s.posted = player
        // Without artwork its program's icon.
        val picture = s.art ?: LinuxNotifications.appIcon(distroId, player.desktopEntry.ifEmpty { player.identity.lowercase() })
        val title = player.title.ifEmpty { player.identity }
        s.session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, player.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, player.album)
                // No length, no position: a live stream.
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (player.lengthMs > 0) player.lengthMs else -1)
                .apply { picture?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build(),
        )
        post(s, title, picture)
    }

    private fun end(key: String) {
        val s = synchronized(shown) { shown.remove(key) } ?: return
        app.getSystemService(NotificationManager::class.java)?.cancel(key, 0)
        s.session.release()
    }

    private fun open(s: Shown) {
        s.session.setCallback(object : MediaSession.Callback() {
            // Its page may stand still while the browser runs (battery/AppPower.kt).
            private fun player() = s.player.also { AppPower.wake(it.pid) }.owner
            override fun onPlay() = s.from.play(player())
            override fun onPause() = s.from.pause(player())
            override fun onStop() = s.from.stop(player())
            override fun onSkipToNext() = s.from.next(player())
            override fun onSkipToPrevious() = s.from.previous(player())
            override fun onSeekTo(pos: Long) = s.from.seekTo(player(), pos)
        }, main)
        s.session.setSessionActivity(tapIntent(s.key))
        s.session.isActive = true
    }

    private fun stateOf(p: LinuxPlayer): PlaybackState {
        var actions = PlaybackState.ACTION_STOP
        if (p.canPlay) actions = actions or PlaybackState.ACTION_PLAY
        if (p.canPause) actions = actions or PlaybackState.ACTION_PAUSE
        if (p.canPlay || p.canPause) actions = actions or PlaybackState.ACTION_PLAY_PAUSE
        if (p.canNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if (p.canPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (p.canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        val state = if (p.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        return PlaybackState.Builder()
            .setActions(actions)
            .setState(state, p.positionMs, if (p.playing) p.rate.toFloat() else 0f, p.positionAtMs)
            .build()
    }

    private fun artOf(distroId: String, p: LinuxPlayer): Bitmap? {
        if (p.art.isEmpty()) return null
        return GuestFiles.hostPath(InstallationStore(app).rootfsDir(distroId), AppPaths.from(app).shareDir, p.art)
            ?.let { IconLoader.decode(it.path, ART_PX) }
    }

    private fun post(s: Shown, title: String, picture: Bitmap?) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)
        val p = s.player
        val style = Notification.MediaStyle().setMediaSession(s.session.sessionToken)
        val b = Notification.Builder(app, CHANNEL)
            .setGroup("media")
            .setSmallIcon(R.drawable.ic_linux_logo)
            .setContentTitle(title)
            .setContentText(p.artist)
            .setSubText(LinuxNotifications.subText(s.distroId, p.identity))
            .setLargeIcon(picture)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(
                if (InstallationStore(app).load(s.distroId)?.locked == true) Notification.VISIBILITY_PRIVATE
                else Notification.VISIBILITY_PUBLIC,
            )
            .setOngoing(p.playing)
            .setContentIntent(tapIntent(s.key))
            .setDeleteIntent(buttonIntent(s.key, DISMISS))
        // Android 13 and newer take the buttons from the session.
        val buttons = listOfNotNull(
            if (p.canPrevious) button(s.key, PREVIOUS, R.drawable.ic_media_skip_previous, R.string.media_previous) else null,
            when {
                p.playing && p.canPause -> button(s.key, PAUSE, R.drawable.ic_media_pause, R.string.media_pause)
                !p.playing && p.canPlay -> button(s.key, PLAY, R.drawable.ic_media_play, R.string.media_play)
                else -> null
            },
            if (p.canNext) button(s.key, NEXT, R.drawable.ic_media_skip_next, R.string.media_next) else null,
        )
        buttons.forEach(b::addAction)
        b.style = style.setShowActionsInCompactView(*buttons.indices.toList().toIntArray())
        try {
            synchronized(shown) { if (shown[s.key] === s) nm.notify(s.key, 0, b.build()) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "media: posting failed", e)
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        val group = LinuxNotifications.GROUP
        nm.createNotificationChannelGroup(NotificationChannelGroup(group, app.getString(R.string.linux_notif_group)))
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, app.getString(R.string.media_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { this.group = group },
        )
    }

    private fun button(key: String, action: String, icon: Int, label: Int) = Notification.Action.Builder(
        Icon.createWithResource(app, icon), app.getString(label), buttonIntent(key, action),
    ).build()

    private fun uri(key: String, action: String): Uri =
        Uri.Builder().scheme("tawc-media").authority("player").appendPath(key).appendPath(action).build()

    private fun buttonIntent(key: String, action: String): PendingIntent = PendingIntent.getBroadcast(
        app, 0,
        Intent(app, ButtonReceiver::class.java).setData(uri(key, action))
            .putExtra(EXTRA_KEY, key).putExtra(EXTRA_ACTION, action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun tapIntent(key: String): PendingIntent = PendingIntent.getActivity(
        app, 0,
        Intent(app, NotificationTapActivity::class.java).setData(uri(key, "open"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_KEY, key),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    class ButtonReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val s = synchronized(shown) { shown[intent.getStringExtra(EXTRA_KEY)] } ?: return
            val owner = s.player.owner
            when (intent.getStringExtra(EXTRA_ACTION)) {
                PLAY -> s.from.play(owner)
                PAUSE -> s.from.pause(owner)
                NEXT -> s.from.next(owner)
                PREVIOUS -> s.from.previous(owner)
                DISMISS -> s.from.dismiss(owner)
            }
        }
    }

    fun isTap(intent: Intent?): Boolean = intent?.hasExtra(EXTRA_KEY) == true

    /**
     * The user tapped the player: its window comes to the front, with the
     * playing tab selected if the program knows how. Blocking, like
     * [LinuxNotifications.handleTap].
     */
    fun handleTap(context: Context, intent: Intent) {
        val s = synchronized(shown) { shown[intent.getStringExtra(EXTRA_KEY)] } ?: return
        val p = s.player
        AppPower.wake(p.pid)
        s.from.raise(p.owner)
        val window = windowOf(NativeBridge.openWindows(), p.pid, p.title)
        if (window == null || !NativeBridge.moveActivityToFront(context, window.activityId)) {
            // Another process of the program's may have it.
            runCatching {
                NativeBridge.nativeNotificationToken(p.pid)?.let { NativeBridge.nativeNotificationFallback(it) }
            }
        }
        // Let the move to the front land while the trampoline is visible.
        Thread.sleep(300)
    }

    /** The window of [pid] that plays [title]: most have it in their own title. */
    internal fun windowOf(windows: List<OpenWindow>, pid: Int, title: String): OpenWindow? =
        windows.filter { it.pid == pid && pid > 0 }.maxWithOrNull(
            compareBy({ title.isNotEmpty() && it.title.contains(title) }, { it.lastFocusedAtMillis }),
        )
}
