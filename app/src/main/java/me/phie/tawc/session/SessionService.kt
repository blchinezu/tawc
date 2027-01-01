package me.phie.tawc.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.phie.tawc.MainActivity
import me.phie.tawc.R
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.folders.Folders
import me.phie.tawc.install.DistroColor
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.TerminalWindows
import me.phie.tawc.ui.DoorDrawable

/**
 * The one foreground service: up exactly while [SessionHolds] has a
 * reason (or stray guest processes remain), so the process is never
 * cached while something in a rootfs could be lost. Every distro with
 * something running has a notification of its own; one of them carries the
 * service. See notes/session-service.md.
 *
 * `onCreate` must stay trivial — `startForegroundService` gives ~5 s to
 * reach `startForeground`.
 */
class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Leftover processes by distro; [SessionSummary.OWN]: of uninstalled ones. */
    private var strays = emptyMap<String, Int>()
    /** Distros whose last hold went: they may have left some. */
    private val tail = HashSet<String>()
    private var held = emptySet<String>()
    private var strayJob: Job? = null
    /** What the last notifications said, and which of them the service stands on. */
    private var shown = emptyMap<String, SessionSummary>()
    private var carrier = SessionSummary.OWN
    /** The texts as posted. */
    private val posted = HashMap<String, String>()
    /** A distro's name, color and badge. */
    private class Face(val name: String, val color: Int, val badge: Icon?)

    private val faces = HashMap<String, Face>()
    private var stopped = false
    private var wakeLock: PowerManager.WakeLock? = null
    /** Microphone and camera types carried now, and whether they were asked for on screen. */
    private var captureTypes = 0
    private var captureOnScreen = false

    override fun onCreate() {
        super.onCreate()
        current = this
        SessionHolds.serviceStarted(this)
        SessionWake.serviceStarted(this)
        ensureChannel()
        clearLeftovers(this)
        shown = parts()
        publish()
        carrier = shown.keys.first()
        goForeground()
        scope.launch {
            SessionWake.locked.collect { on ->
                if (stopped) return@collect
                if (on) acquireLocks() else releaseLocks()
                notifyNow()
            }
        }
        // The toggle's label, when a hold keeps the locks either way.
        scope.launch {
            SessionWake.held.collect { if (!stopped) notifyNow() }
        }
        scope.launch {
            me.phie.tawc.battery.AppPower.pausedWindows.collect { if (!stopped) notifyNow() }
        }
        scope.launch {
            DistroClose.closing.collect { if (!stopped) notifyNow() }
        }
        scope.launch {
            Folders.uploading.collect { if (!stopped) notifyNow() }
        }
        scope.launch {
            SessionHolds.reasons.collect { if (!stopped) onReasons(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService must be answered, even when
        // already in the foreground.
        goForeground()
        when (intent?.action) {
            ACTION_EXIT -> SessionExit.exit(applicationContext, keyOf(intent))
            ACTION_WAKE -> keyOf(intent).let { SessionWake.set(it, it !in SessionWake.held.value) }
            ACTION_REPOST -> notifyNow(again = true)
        }
        // Not sticky: after a process kill every guest is dead, and a
        // restart would call startForeground from the background.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Only an explicit removal (recents swipe) lands here, never a
     * system kill. A terminal window's card closes that one, also when
     * Android had already dropped its Activity. Swiping TAWC's home away
     * closes nothing: installs go on ([me.phie.tawc.terminal.Runs]).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        TerminalWindows.idOf(rootIntent)?.let(TerminalWindows::close)
    }

    override fun onDestroy() {
        if (current === this) {
            current = null
            mutableRunning.value = emptyMap()
        }
        SessionHolds.serviceStopped(this)
        SessionWake.serviceStopped(this)
        releaseLocks()
        scope.cancel()
        cancelPosted()
        super.onDestroy()
    }

    private fun onReasons(reasons: List<Reason>) {
        val now = SessionSummary.of(reasons).keys - SessionSummary.OWN
        val left = held - now
        held = now
        tail += left
        tail -= now
        if (reasons.isNotEmpty()) strays = strays - now - SessionSummary.OWN
        if (reasons.isEmpty() || tail.isNotEmpty()) {
            startStrayWatch()
            if (reasons.isEmpty() || left.isNotEmpty()) rescanStrays()
        } else {
            strayJob?.cancel()
            strayJob = null
        }
        notifyNow()
    }

    /**
     * Tail state: a distro, or all of them, without an explicit hold left.
     * Stay up while guest processes (`nohup`, `setsid`, a daemon a GUI app
     * left) remain, re-scanning slowly; this is the only state that polls.
     */
    private fun startStrayWatch() {
        if (strayJob?.isActive == true) return
        strayJob = scope.launch {
            var soon = true
            while (true) {
                val all = SessionHolds.reasons.value.isEmpty()
                val asked = tail.toSet()
                val count = withContext(Dispatchers.IO) {
                    // The audio stack serves holds and takes none: with
                    // none left it goes, before it could count as strays.
                    if (all) AudioStack.stopIfIdle()
                    // Session buses serve programs; with none left in any
                    // distro they go too, before the service does.
                    countGuests(asked.takeUnless { all }).also {
                        if (all && it.isEmpty()) me.phie.tawc.notify.SessionBus.stopAllIfIdle()
                    }
                }
                val reasons = SessionHolds.reasons.value
                // No suspension between the check and stopSelf: starts are
                // posted to this thread (see install), so none can land
                // in between and be torn down unanswered.
                if (all && count.isEmpty() && SessionHolds.serviceStopIfIdle(this@SessionService)) {
                    stopped = true
                    mutableRunning.value = emptyMap()
                    SessionWake.serviceStopped(this@SessionService)
                    releaseLocks()
                    ServiceCompat.stopForeground(this@SessionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    cancelPosted()
                    stopSelf()
                    return@launch
                }
                // An acquire may have landed during the scan.
                val holding = SessionSummary.of(reasons).keys
                strays = count - holding
                if (reasons.isNotEmpty()) strays = strays - SessionSummary.OWN
                tail -= asked.filterTo(HashSet()) { it !in strays }
                tail += strays.keys - SessionSummary.OWN
                // One audio stack serves all distros, from the one that started it.
                DistroClose.inUse().firstOrNull()?.let { next ->
                    for (id in asked - holding - strays.keys) AudioStack.move(id, next)
                }
                notifyNow()
                if (reasons.isNotEmpty() && tail.isEmpty()) return@launch
                // What just lost its last window is often still ending.
                val pause = if (soon) STRAY_SOON_MS else if (reasons.isEmpty()) STRAY_POLL_MS else STRAY_POLL_BESIDE_MS
                soon = false
                if (withTimeoutOrNull(pause) { rescan.receive() } != null) soon = true
            }
        }
    }

    /** By distro, in just [only] if given; nothing for those without any. */
    private fun countGuests(only: Set<String>?): Map<String, Int> = try {
        val installs = InstallationStore(this).list().filter { only == null || it.id in only }
        GuestServices.withoutServices(ProcessScanner.scan(this, installs).processes)
            // With [only], the other distros' look like an uninstalled one's.
            .filter { only == null || it.ownerInstallId != null }
            .groupingBy { it.ownerInstallId ?: SessionSummary.OWN }.eachCount()
    } catch (t: Throwable) {
        Log.w(TAG, "stray scan failed", t)
        emptyMap()
    }

    /** Non-reference-counted: toggling twice never stacks. */
    private fun acquireLocks() {
        val wake = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        // No timeout: the user asked for it, and it goes with the service.
        @Suppress("WakelockTimeout")
        wake.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    /** The notifications to show now, at least one. */
    private fun parts(): Map<String, SessionSummary> {
        val reasons = SessionHolds.reasons.value
        // Not looked for leftovers yet: as it was, instead of gone for a moment.
        val waiting = shown.filterKeys { it in tail && it !in strays }
        val now = waiting + SessionSummary.of(reasons, strays)
        if (now.isNotEmpty()) return now
        // The display server outlives its last window by a second.
        shown[carrier]?.let { return mapOf(carrier to it) }
        val windows = reasons.filterIsInstance<Reason.Compositor>().sumOf { it.windowCount }
        return mapOf(SessionSummary.OWN to SessionSummary(windows = windows))
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        val capture = Capture.foregroundTypes()
        if (capture != 0) {
            try {
                ServiceCompat.startForeground(this, idOf(carrier), buildNotification(carrier), type or capture)
                captureTypes = capture
                captureOnScreen = Capture.onScreen
                return
            } catch (e: SecurityException) {
                // Android 14+ gives them only to an app on screen: again
                // when TAWC is back there.
                Log.i(TAG, "session: no microphone or camera in the background: ${e.message}")
            }
        }
        captureTypes = 0
        ServiceCompat.startForeground(this, idOf(carrier), buildNotification(carrier), type)
    }

    /**
     * Follow [Capture]. Before Android 14 types asked for in the background
     * are accepted but do nothing, so those are asked for again on screen,
     * and so is the whole service when Android has taken it down ([takenDown]).
     */
    private fun followCapture() {
        if (stopped) return
        val want = Capture.foregroundTypes()
        if (want != captureTypes || (want != 0 && !captureOnScreen && Capture.onScreen)) {
            goForeground()
        } else if (Capture.onScreen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            takenDown(Build.VERSION.SDK_INT, want, foregroundServiceType)
        ) {
            try {
                goForeground()
            } catch (e: IllegalStateException) {
                // Left the screen again just now; the next time then.
                Log.i(TAG, "session: not in the foreground: ${e.message}")
            }
        }
    }

    /** [again]: also those that say the same as before (the user swiped one away). */
    private fun notifyNow(again: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val parts = parts()
        shown = parts
        publish()
        faces.keys.retainAll(parts.keys)
        if (!parts.keys.containsAll(SessionWake.held.value)) SessionWake.retain(parts.keys)
        if (carrier !in parts) {
            val old = carrier
            carrier = parts.keys.first()
            try {
                goForeground()
            } catch (e: IllegalStateException) {
                // Taken down by Android ([takenDown]): shown all the same.
                Log.i(TAG, "session: not in the foreground: ${e.message}")
            }
            nm.cancel(idOf(old))
            posted -= old
        }
        for (key in parts.keys) {
            val says = signature(key)
            if (!again && posted[key] == says) continue
            nm.notify(idOf(key), buildNotification(key))
            posted[key] = says
        }
        for (key in posted.keys - parts.keys) {
            nm.cancel(idOf(key))
            posted -= key
        }
    }

    private fun publish() {
        val before = mutableRunning.value
        mutableRunning.value = (shown - SessionSummary.OWN).mapValues { (id, s) -> Running(before[id]?.since ?: System.currentTimeMillis(), s) }
    }

    private fun cancelPosted() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        for (key in posted.keys) nm.cancel(idOf(key))
        posted.clear()
    }

    private fun title(key: String): String {
        if (key == SessionSummary.OWN) return getString(R.string.session_notification_title)
        return getString(R.string.session_notification_distro, face(key).name)
    }

    private fun face(key: String): Face = faces.getOrPut(key) {
        val inst = InstallationStore(this).load(key) ?: return@getOrPut Face(key, 0, null)
        val name = DistroRegistry.displayLabel(inst)
        val color = DistroColor.of(inst).tones(dark = false, black = false).main
        val badge = Icon.createWithBitmap(DoorDrawable(color, Color.WHITE, DoorDrawable.letterOf(name)).toSquare((BADGE_DP * resources.displayMetrics.density).toInt()))
        Face(name, color, badge)
    }

    /** Everything about [key]'s notification that can change. */
    private fun signature(key: String): String {
        val s = shown[key] ?: SessionSummary()
        return listOf(title(key), if (key == SessionSummary.OWN) 0 else face(key).color, describe(key, s), s.zerotier, key in SessionWake.held.value, isClosing(key)).joinToString("\n")
    }

    private fun isClosing(key: String) = key in DistroClose.closing.value

    private fun buildNotification(key: String): Notification {
        val summary = shown[key] ?: SessionSummary()
        val text = describe(key, summary)
        val b = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title(key))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(homePendingIntent(key))
            .setOngoing(true)
            // On its own, not in a bundle with the programs' (notes/notifications.md "Groups").
            .setGroup("session" + if (key == SessionSummary.OWN) "" else ":$key")
            // Android 14+ lets the user swipe ongoing notifications away:
            // any start puts it back (goForeground in onStartCommand).
            .setDeleteIntent(servicePendingIntent(3, ACTION_REPOST, key))
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (key != SessionSummary.OWN) face(key).let {
            if (it.badge != null) b.setColor(it.color).setLargeIcon(it.badge)
        }
        // ZeroTier networks each get a line in the expanded view.
        if (summary.zerotier.isNotEmpty()) {
            b.style = Notification.BigTextStyle().bigText((listOf(text) + summary.zerotier).joinToString("\n"))
        }
        if (isClosing(key)) return b.build()
        return b
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_close),
                    getString(R.string.session_notification_exit),
                    servicePendingIntent(1, ACTION_EXIT, key),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_terminal),
                    getString(
                        if (key in SessionWake.held.value) R.string.session_notification_release_wake
                        else R.string.session_notification_keep_awake,
                    ),
                    servicePendingIntent(2, ACTION_WAKE, key),
                ).build(),
            )
            .build()
    }

    private fun describe(key: String, s: SessionSummary): String {
        if (isClosing(key)) {
            val left = Folders.uploading.value[key] ?: return getString(R.string.session_closing)
            return resources.getQuantityString(R.plurals.folders_session_closing, left, left)
        }
        val parts = ArrayList<String>()
        val paused = me.phie.tawc.battery.AppPower.pausedWindows.value[key] ?: me.phie.tawc.battery.AppPower.Paused()
        fun withPaused(all: String, count: Int, n: Int) =
            n.coerceAtMost(count).let { if (it > 0) getString(R.string.session_windows_paused, all, it) else all }
        if (s.terminals > 0) {
            parts += withPaused(resources.getQuantityString(R.plurals.session_terminals, s.terminals, s.terminals), s.terminals, paused.terminals)
        }
        if (s.windows > 0) {
            val windows = resources.getQuantityString(R.plurals.session_windows, s.windows, s.windows)
            parts += withPaused(windows, s.windows, paused.windows)
        }
        when (s.commands.size) {
            0 -> Unit
            1 -> parts += getString(R.string.session_running_command, s.commands[0])
            else -> parts += resources.getQuantityString(
                R.plurals.session_commands, s.commands.size, s.commands.size,
            )
        }
        if (s.strays > 0) {
            parts += resources.getQuantityString(R.plurals.session_strays, s.strays, s.strays)
        }
        if (s.remote) {
            parts += getString(R.string.session_remote)
            if (s.remoteClients > 0) {
                parts += resources.getQuantityString(R.plurals.session_remote_clients, s.remoteClients, s.remoteClients)
            }
        }
        if (parts.isEmpty() && s.zerotier.isNotEmpty()) {
            parts += resources.getQuantityString(R.plurals.session_zerotier, s.zerotier.size, s.zerotier.size)
        }
        if (parts.isEmpty() && s.folders > 0) parts += resources.getQuantityString(R.plurals.folders_session, s.folders, s.folders)
        // Only a windowless compositor (e.g. serving a clipboard client).
        if (parts.isEmpty()) parts += getString(R.string.session_display_server)
        if (key in SessionWake.held.value) parts += getString(R.string.session_awake)
        return parts.joinToString(" · ")
    }

    private fun homePendingIntent(key: String): PendingIntent {
        val intent = if (key != SessionSummary.OWN) MainActivity.openIntent(this, key) else {
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        }
        intent.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this, idOf(key), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun servicePendingIntent(requestCode: Int, action: String, key: String): PendingIntent = PendingIntent.getService(
        this, requestCode,
        // The data tells the distros' apart.
        Intent(this, SessionService::class.java).setAction(action).setData(Uri.fromParts("tawc-session", key, null)),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.session_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.session_channel_description)
                    setShowBadge(false)
                },
            )
        }
        try { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "tawc"
        private const val OWN_ID = 1
        /** Distros' ids: this and 24 bits of their name's hash. */
        private const val DISTRO_ID = 0x5e000000

        internal fun idOf(key: String): Int =
            if (key == SessionSummary.OWN) OWN_ID else DISTRO_ID or (key.hashCode() and 0xffffff)

        private fun keyOf(intent: Intent): String = intent.data?.schemeSpecificPart.orEmpty()

        /** Only the one the service stands on goes with a killed process. */
        private fun clearLeftovers(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            runCatching {
                for (n in nm.activeNotifications) {
                    if (n.tag == null && n.id and 0xffffff.inv() == DISTRO_ID) nm.cancel(n.id)
                }
            }
        }

        /** A distro in which something runs. */
        data class Running(val since: Long, val summary: SessionSummary)

        private val mutableRunning = MutableStateFlow<Map<String, Running>>(emptyMap())

        /** Those with a notification, by id. */
        val running: StateFlow<Map<String, Running>> get() = mutableRunning

        /** A distro has another name or color. Any thread. */
        fun labelsChanged() {
            Handler(Looper.getMainLooper()).post {
                current?.let {
                    it.faces.clear()
                    it.notifyNow(again = true)
                }
            }
        }

        /** Distros with a notification. Main thread. */
        fun shownDistros(): Set<String> {
            val s = current ?: return emptySet()
            return SessionSummary.of(SessionHolds.reasons.value, s.strays).keys + s.tail - SessionSummary.OWN
        }

        /** Every notification's key. Main thread. */
        internal fun shownKeys(): Set<String> = current?.shown?.keys.orEmpty()

        private const val CHANNEL_ID = "tawc_session"
        private const val BADGE_DP = 56
        private const val LEGACY_CHANNEL_ID = "tawc_compositor"
        private const val ACTION_EXIT = "me.phie.tawc.session.EXIT"
        private const val ACTION_WAKE = "me.phie.tawc.session.WAKE"
        private const val ACTION_REPOST = "me.phie.tawc.session.REPOST"
        private const val WAKE_LOCK_TAG = "tawc:session"
        private const val STRAY_SOON_MS = 2_000L
        private const val STRAY_POLL_MS = 15_000L
        /** While another distro is held anyway. */
        private const val STRAY_POLL_BESIDE_MS = 60_000L

        private val loggedStartFailure = AtomicBoolean(false)

        /** Main thread. */
        private var current: SessionService? = null

        /**
         * With Android's battery setting for TAWC on "Restricted" the service
         * leaves the foreground whenever TAWC does, and stays out of it, also
         * once the setting is changed. The only sign is the type it carries;
         * before Android 14 that is 0 anyway unless something records.
         */
        internal fun takenDown(sdk: Int, captureTypes: Int, carried: Int): Boolean =
            carried == 0 && (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE || captureTypes != 0)

        /** [Capture.foregroundTypes] may have changed, or a TAWC screen came up. Main thread. */
        fun captureChanged() {
            current?.followCapture()
        }

        private val rescan = Channel<Unit>(Channel.CONFLATED)

        /** Re-scan for strays now instead of at the next poll (after
         *  Exit has killed them). Any thread. */
        fun rescanStrays() {
            rescan.trySend(Unit)
        }

        /**
         * Hook [SessionHolds] up to this service. `Application.onCreate`.
         *
         * Starts always run on the main thread, the same thread that
         * decides to stop. A `startForegroundService` from another thread
         * could otherwise land between "nothing is held" and `stopSelf`;
         * the service then dies with that start unanswered and Android
         * kills the whole process
         * (`ForegroundServiceDidNotStartInTimeException`) — guests included.
         */
        fun install(context: Context) {
            val app = context.applicationContext
            val main = Handler(Looper.getMainLooper())
            SessionHolds.starter = {
                if (Looper.myLooper() == Looper.getMainLooper()) start(app) else main.post { start(app) }
            }
            main.post { if (current == null) clearLeftovers(app) }
        }

        private fun start(app: Context) {
            // Released again before we got here: nothing to protect.
            if (SessionHolds.reasons.value.isEmpty()) return
            run {
                try {
                    app.startForegroundService(Intent(app, SessionService::class.java))
                } catch (e: IllegalStateException) {
                    // Android 12+: ForegroundServiceStartNotAllowedException
                    // when nothing of ours is visible (debug broker without
                    // --foreground-app). Run unprotected rather than fail
                    // the spawn; the next acquire retries.
                    if (loggedStartFailure.compareAndSet(false, true)) {
                        Log.w(TAG, "session service start refused; running unprotected: ${e.message}")
                    }
                }
            }
        }
    }
}
