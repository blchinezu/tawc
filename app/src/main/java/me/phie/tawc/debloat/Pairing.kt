package me.phie.tawc.debloat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import kotlin.concurrent.thread

/**
 * Making Android trust TAWC's adb key, once per distro. Android shows a
 * code in a dialog that closes when its page is left, so the code is typed
 * into a notification of TAWC's ([PairingService]).
 */
object Pairing {
    sealed interface State {
        data object Off : State
        /** Android doesn't show a code yet. */
        data object Looking : State
        /** It shows one, at [address]. [again]: what was typed for it was refused; Android keeps the code for more tries. */
        data class Ready(val address: String, val again: Boolean = false) : State
        data object Working : State
        /** Refused; the next code comes with a new address. */
        data object Refused : State
        /** Paired, but no connection came up. */
        data object Broken : State
        data object Done : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    val isGoingOn: Boolean get() = state.value.let { it != State.Off && it != State.Done && it != State.Broken }

    private var search: WirelessDebugging.Search? = null

    /** Where Android shows a code now, whatever the state. */
    private var shown: String? = null
    private var inst: Installation? = null
    private var task = 0

    /** Wireless debugging, before the user switched it on for this. */
    private var wasOff = false

    /** [taskId]: the screen that comes back once it worked. */
    @Synchronized
    fun start(context: Context, installation: Installation, taskId: Int) {
        val app = context.applicationContext
        inst = installation
        task = taskId
        if (search != null) return
        _state.value = State.Looking
        shown = null
        search = WirelessDebugging.Search(app, WirelessDebugging.PAIRING, ::onCode)
        wasOff = !WirelessDebugging.isOn(app)
        try {
            app.startForegroundService(Intent(app, PairingService::class.java))
        } catch (e: IllegalStateException) {
            Log.w("tawc", "debloater: no pairing notification: ${e.message}")
        }
    }

    @Synchronized
    private fun onCode(address: String?) {
        shown = address
        val s = _state.value
        if (address != null && s != State.Working && s != State.Done) _state.value = State.Ready(address)
        else if (address == null && s is State.Ready) _state.value = if (s.again) State.Refused else State.Looking
    }

    /** The code as typed; anything but digits in it is ignored. */
    fun submit(context: Context, typed: String) {
        val app = context.applicationContext
        val code = typed.filter(Char::isDigit)
        val installation: Installation
        val address: String
        synchronized(this) {
            address = (_state.value as? State.Ready)?.address ?: return
            installation = inst ?: return
            _state.value = State.Working
        }
        thread(name = "tawc-debloater-pair", isDaemon = true) {
            val next = try {
                if (DebloatLink.pair(installation, address, code)) {
                    // Seen off, then on; an Android that hides the switch never shows that.
                    if (wasOff && WirelessDebugging.isOn(app)) DebloatLink.switchOffLater()
                    DebloatLink.connect(installation)
                    DebloatLink.front(task)
                    State.Done
                } else {
                    State.Refused
                }
            } catch (e: Exception) {
                Log.w("tawc", "debloater: pairing failed", e)
                if (DebloatLink.isPaired(installation.id)) State.Broken else State.Refused
            }
            synchronized(this) {
                // Stopped meanwhile.
                if (_state.value != State.Working) return@synchronized
                _state.value = if (next == State.Refused) shown?.let { State.Ready(it, again = true) } ?: next else next
                if (next == State.Done || next == State.Broken) endSearch()
            }
        }
    }

    @Synchronized
    fun stop() {
        endSearch()
        _state.value = State.Off
    }

    private fun endSearch() {
        search?.close()
        search = null
    }
}

/** Keeps TAWC going behind Android's settings, with the notification that takes the code. */
class PairingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        // High: the field for the code must come up over Android's page.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.debloater_channel), NotificationManager.IMPORTANCE_HIGH)
                .apply { setShowBadge(false) },
        )
        goForeground()
        scope.launch {
            Pairing.state.collect { s ->
                if (s == Pairing.State.Off || s == Pairing.State.Done || s == Pairing.State.Broken) stopSelf()
                else nm.notify(NOTIFICATION_ID, build(s))
            }
        }
        scope.launch {
            delay(GIVE_UP_MS)
            Pairing.stop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_CODE -> RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.let { Pairing.submit(this, it.toString()) }
            ACTION_STOP -> Pairing.stop()
        }
        // The field spins until the notification is posted again.
        val s = Pairing.state.value
        if (s == Pairing.State.Off || s == Pairing.State.Done) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, build(Pairing.state.value), type)
    }

    private fun build(state: Pairing.State): Notification {
        val ready = state is Pairing.State.Ready
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_debloater)
            .setContentTitle(getString(if (ready) R.string.debloater_pair_ready else R.string.debloater_pair_title))
            .setOngoing(true)
            // Else Android 17 folds it up with TAWC's other one, and the field with it.
            .setGroup("debloater")
            // Comes up again only once there is a code to type.
            .setOnlyAlertOnce(!ready)
            .setCategory(Notification.CATEGORY_STATUS)
            .setDeleteIntent(service(1, ACTION_STOP, PendingIntent.FLAG_IMMUTABLE))
        val text = getString(
            when (state) {
                is Pairing.State.Ready -> if (state.again) R.string.debloater_pair_again else R.string.debloater_pair_ready_text
                Pairing.State.Working -> R.string.debloater_pair_working
                Pairing.State.Refused -> R.string.debloater_pair_refused
                else -> R.string.debloater_pair_looking
            },
        )
        b.setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (ready) {
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_debloater),
                    getString(R.string.debloater_pair_type),
                    service(2, ACTION_CODE, mutable),
                ).addRemoteInput(RemoteInput.Builder(CODE).setLabel(getString(R.string.debloater_pair_hint)).build())
                    .setAllowGeneratedReplies(false)
                    .build(),
            )
        }
        b.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_close), getString(R.string.action_cancel),
                service(1, ACTION_STOP, PendingIntent.FLAG_IMMUTABLE),
            ).build(),
        )
        return b.build()
    }

    private fun service(request: Int, action: String, flag: Int): PendingIntent = PendingIntent.getService(
        this, request, Intent(this, PairingService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or flag,
    )

    private companion object {
        const val CHANNEL_ID = "tawc_debloater"
        const val NOTIFICATION_ID = 8
        const val CODE = "code"
        const val ACTION_CODE = "me.phie.tawc.debloat.CODE"
        const val ACTION_STOP = "me.phie.tawc.debloat.STOP"
        const val GIVE_UP_MS = 10 * 60_000L
    }
}
