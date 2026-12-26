package me.phie.tawc.battery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.FileObserver
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.phie.tawc.Settings
import me.phie.tawc.audio.AudioBridge
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.notify.SessionBus
import me.phie.tawc.session.Capture
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.share.ScreenShares
import me.phie.tawc.tasks.GuestServices
import java.io.Closeable
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Saves battery by slowing down, pausing and closing Linux apps
 * (notes/battery.md): follows their windows and what they are used for, asks
 * [PowerPolicy], and acts through the compositor library's app_control.rs.
 *
 * Everything runs on one executor thread; the entry points only queue. Its
 * timers stand still while the device sleeps, which is fine: a sleeping
 * device runs no app either, and nothing here may wake it up.
 */
internal object AppPower {
    private const val TAG = "tawc"
    /** While a download or an install is running, look again this often. */
    private const val BUSY_CHECK_MS = 30_000L
    /** Closing waits this long after it is due: the device may have just
     *  woken up because the user is coming back. */
    private const val CLOSE_ARM_MS = 5_000L
    /** An app gets this long to close when asked. */
    private const val CLOSE_WAIT_MS = 30_000L
    private const val TERMINATE_WAIT_MS = 5_000L
    /** A sound device goes this long after the last app that could use it. */
    private const val DEVICE_ALONE_MS = 60_000L
    /** After its last window an app gets this long to end by itself. */
    private const val LEFTOVER_CHECK_MS = 5_000L
    /** How long PipeWire's "offers no device" is believed: asking starts a
     *  program in the distro, and a browser is paused many times a day. */
    private const val NO_DEVICE_MS = 10 * 60_000L

    // app_control.rs
    private const val PAUSE = 0
    private const val RESUME = 1
    private const val TERMINATE = 2
    private const val KILL = 3

    private data class Window(
        val id: String,
        val pid: Int,
        val installId: String,
        val entryId: String,
        val x11: Boolean,
        val visible: Boolean,
    )

    /** [own]: the app has choices of its own. */
    private class Rules(val own: Boolean, val rules: BatteryRules)

    private enum class Closing(val waitMs: Long) {
        ASKED(CLOSE_WAIT_MS),
        TERMINATED(TERMINATE_WAIT_MS),
        KILLED(TERMINATE_WAIT_MS),
    }

    /** One running app: processes that are paused and closed together. */
    private class App(val roots: IntArray, val sids: IntArray, val tty: Boolean) {
        var windows: List<Window> = emptyList()
        /** [windows] are gone, but it may still run (see [AppPower.windowless]). */
        var windowless = false
        /** When to see whether it does. */
        var leftoverCheckAt = 0L
        var level = Level.NORMAL
        var throttled = false
        /** Woken for something, or a window of it was closed. */
        var wokenAt = 0L
        /** The microphone, a camera, sound or a share was in use then. */
        var usedAt = 0L
        /** A download or an install was running then... */
        var busyAt = 0L
        /** ...and counts as running until then. */
        var busyUntil = 0L
        /** When to look for one again while it runs in slices. */
        var sliceCheckAt = 0L
        /** Known since [describe]. */
        var pids: Set<Int> = emptySet()
        var programs: List<String> = emptyList()
        /** Offers a microphone or speaker to other apps. */
        var soundDevice = false
        /** PipeWire didn't say; when to ask again. */
        var askDeviceAt = 0L
        /** It said no for these processes, which holds for a while. */
        var noDevice: Set<Int> = emptySet()
        var noDeviceUntil = 0L
        /** Something that could use the device runs beside it, or did. */
        var company = false
        var hadCompany = false
        var aloneSince = 0L
        /** Uptime at which closing became due. */
        var closeDueAt = 0L
        var closing: Closing? = null
        var closingUntil = 0L
        var refusedClose = false
        var slicer: ScheduledFuture<*>? = null
        var watches: List<Closeable> = emptyList()

        val installId get() = windows.first().installId
        val visible get() = windows.any { it.visible }
        fun overlaps(other: App) = roots.any { it in other.roots } || sids.any { it in other.sids }
        fun isSame(other: App) = roots.contentEquals(other.roots) && sids.contentEquals(other.sids)
        override fun toString() = windows.firstOrNull()?.run { entryId.ifEmpty { id } } ?: roots.joinToString()
    }

    private lateinit var app: Context
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tawc-power").apply { isDaemon = true }
    }

    @Volatile private var windows: List<Window> = emptyList()
    @Volatile private var charging = false
    /** Distros with a terminal or a remote login. */
    @Volatile private var shells: Set<String> = emptySet()

    // Executor thread only.
    private var apps: List<App> = emptyList()
    /** Still followed without a window: a sound device, which serves other
     *  apps without one (Easy Effects), and what is left of a force close. */
    @Volatile private var windowless: List<App> = emptyList()
    private val hiddenAt = HashMap<String, Long>()
    private var inUse = false
    private var sharing = false
    /** [inUse] and [sharing], or they just ended. */
    private var usedNow = false
    private var sharedNow = false
    private var unpluggedAt = 0L
    private var next: ScheduledFuture<*>? = null
    private val rules = HashMap<Pair<String, String>, Rules>()
    private val supported = HashMap<String, Boolean>()

    private val mutablePausedWindows = MutableStateFlow(0)
    /** For the notification: how many open windows belong to paused apps. */
    val pausedWindows: StateFlow<Int> get() = mutablePausedWindows

    /** `Application.onCreate`. */
    fun init(context: Context) {
        app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val now = intent.action == Intent.ACTION_POWER_CONNECTED
                    if (now == charging) return
                    charging = now
                    queue { if (!now) unpluggedAt = SystemClock.elapsedRealtime() }
                }
            },
            filter,
        )
        charging = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 } ?: false
        CoroutineScope(Dispatchers.Default).launch {
            SessionHolds.reasons.map { reasons ->
                reasons.mapNotNullTo(HashSet()) {
                    when (it) {
                        is Reason.Terminal -> it.distroId
                        is Reason.Remote -> it.distroId
                        else -> null
                    }
                }
            }.distinctUntilChanged().collect {
                shells = it
                useChanged()
            }
        }
    }

    /** After the compositor library is loaded: an earlier TAWC that crashed
     *  may have left paused programs. Before any program can start. */
    fun resumeLeftovers() {
        val n = NativeBridge.nativeResumeLeftovers()
        if (n > 0) Log.i(TAG, "battery: continued $n stopped processes")
    }

    /** The open windows, or anything about them, changed. */
    fun windowsChanged(open: List<OpenWindow>) {
        if (!::app.isInitialized || !Settings.batterySaving) return
        val now = open.filter { it.pid > 0 && it.installId.isNotEmpty() }
            .map {
                // Started from a tile, it is that tile's app, whatever its
                // window says (LibreOffice's start dialog).
                val launch = LaunchRegistry.get(it.activityId)
                Window(it.activityId, it.pid, it.installId, launch?.desktopId ?: it.desktopId, it.x11, it.visible)
            }
            .sortedBy { it.id }
        // Mostly titles and focus.
        if (now == windows) return
        windows = now
        queue()
    }

    /** The microphone, the cameras, sound, a screen share or a terminal started or ended. */
    fun useChanged() {
        if (windows.isNotEmpty() || windowless.isNotEmpty()) queue()
    }

    /** The battery choices of a distro or an app changed. */
    fun settingsChanged() = queue {
        rules.clear()
        supported.clear()
    }

    /** Something needs an answer from process [pid]: let its app run for a
     *  while if it is paused. Any thread. */
    fun wake(pid: Int) {
        if (pid <= 0 || (windows.isEmpty() && windowless.isEmpty())) return
        executor.execute { (apps + windowless).firstOrNull { it.level >= Level.SLICED && pid in it.pids }?.let(::wake) }
    }

    private fun wake(a: App) {
        if (a.level < Level.SLICED) return
        a.wokenAt = SystemClock.elapsedRealtime()
        evaluate()
    }

    private fun queue(first: () -> Unit = {}) {
        if (!::app.isInitialized) return
        executor.execute {
            first()
            evaluate()
        }
    }

    private fun evaluate() {
        next?.cancel(false)
        next = null
        val recheckIn = try {
            continueShown()
            follow()
            (apps + windowless).mapNotNull { step(it) }.minOrNull()
        } catch (t: Throwable) {
            Log.e(TAG, "battery: leaving all apps alone", t)
            for (a in apps + windowless) runCatching { setLevel(a, Level.NORMAL) }
            null
        }
        mutablePausedWindows.value = apps.filter { it.level == Level.PAUSED }.sumOf { it.windows.size }
        if (recheckIn != null) {
            next = executor.schedule(::evaluate, recheckIn.coerceAtLeast(100), TimeUnit.MILLISECONDS)
        }
    }

    /** A paused app is on screen again: it runs before anything else is looked at. */
    private fun continueShown() {
        val shown = windows.filter { it.visible }.mapTo(HashSet()) { it.id }
        for (a in apps) if (a.level >= Level.SLICED && a.windows.any { it.id in shown }) setLevel(a, Level.NORMAL)
    }

    /** Bring [apps] up to date with [windows]. */
    private fun follow() {
        val now = SystemClock.elapsedRealtime()
        val open = windows
        for (w in open) if (w.visible) hiddenAt.remove(w.id) else hiddenAt.putIfAbsent(w.id, now)
        hiddenAt.keys.retainAll(open.mapTo(HashSet()) { it.id })

        val before = inUse to sharing
        sharing = ScreenShares.active
        inUse = sharing || Capture.recording || AudioBridge.playing
        usedNow = inUse || before.first
        sharedNow = sharing || before.second

        val old = (apps + windowless).toMutableList()
        apps = groups(open).map { fresh ->
            val known = old.firstOrNull { it.isSame(fresh) } ?: return@map fresh.also { it.wokenAt = now }
            old.remove(known)
            // It may have questions about a window that was just closed.
            if (known.windows.any { w -> fresh.windows.none { it.id == w.id } }) known.wokenAt = now
            known.windows = fresh.windows
            known.windowless = false
            known
        }
        windowless = old.filter { a ->
            if (!a.windowless) {
                a.windowless = true
                a.windows = a.windows.map { it.copy(visible = false) }
                a.leftoverCheckAt = now + LEFTOVER_CHECK_MS
                a.wokenAt = now
                setLevel(a, Level.NORMAL)
            }
            stillMatters(a, now).also { if (!it) setLevel(a, Level.NORMAL) }
        }
    }

    /** Whether to go on following [a], which has no window anymore. */
    private fun stillMatters(a: App, now: Long): Boolean {
        // Its processes may be part of an entry in [apps] now.
        if (a.tty || a.refusedClose || apps.any { it.overlaps(a) }) return false
        if (now < a.leftoverCheckAt) return true
        describe(a, now)
        return a.pids.isNotEmpty() && (a.soundDevice || a.closing != null)
    }

    private fun groups(open: List<Window>): List<App> {
        if (open.isEmpty()) return emptyList()
        val lines = NativeBridge.nativeAppGroups(
            open.map { it.pid }.distinct().toIntArray(), GuestServices.leaders(),
        ).orEmpty().lines().filter { it.isNotEmpty() }
        return lines.map { line ->
            val (roots, sids, tty) = line.split(';')
            fun ints(s: String) = s.split(',').filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray()
            App(ints(roots), ints(sids), tty == "1").also { a -> a.windows = open.filter { it.pid in a.roots } }
        }
    }

    /** Bring [a] to where it should be. Returns the milliseconds after which
     *  to look again, if time changes anything. */
    private fun step(a: App): Long? {
        // A terminal program, or one with a terminal in it: whatever runs
        // there is the user's to stop. Only tawcroot was tried.
        if (a.tty || !supported(a.installId)) {
            limitFrameRate(a, false)
            setLevel(a, Level.NORMAL)
            return null
        }
        val now = SystemClock.elapsedRealtime()
        if (a.visible) {
            a.refusedClose = false
            a.closing = null
        }
        a.closing?.let { return continueClosing(a, it) }

        val r = rulesOf(a)
        limitFrameRate(a, r.foreground == PowerMode.THROTTLED && !(r.onlyOnBattery && charging))
        if (a.askDeviceAt in 1..now) describe(a, now)
        followSoundDevice(a, now)
        if (servesX11Paste(a)) {
            a.busyAt = now
            a.busyUntil = now + BUSY_CHECK_MS
        }
        // Whose sound or call it is isn't known, but not that of an app
        // that stands still. Its window could be the shared one.
        val paused = a.level == Level.PAUSED
        if (if (paused) sharedNow else usedNow) a.usedAt = now
        val lastUse = maxOf(a.usedAt, a.busyAt)
        val hidden = a.windows.maxOf { hiddenAt[it.id] ?: 0L }
        val unplugged = if (r.onlyOnBattery) unpluggedAt else 0L
        val idleSince = maxOf(hidden, a.wokenAt, unplugged, lastUse)
        val state = PowerPolicy.State(
            visible = a.visible,
            inUse = (if (paused) sharing else inUse) || now < a.busyUntil,
            idleSince = idleSince,
            settleMs = if (a.usedAt > 0 && idleSince == a.usedAt) PowerPolicy.AFTER_USE_MS else PowerPolicy.SETTLE_MS,
            soundDevice = a.soundDevice && a.company,
            refusedClose = a.refusedClose,
        )
        var decision = PowerPolicy.decide(r, charging, state, now)
        val check = decision.level != a.level || (a.level == Level.SLICED && now >= a.sliceCheckAt)
        if (decision.level >= Level.SLICED && check) {
            if (a.level < Level.SLICED) describe(a, now)
            if (busy(a)) {
                a.busyAt = now
                a.busyUntil = now + BUSY_CHECK_MS
                decision = PowerPolicy.decide(r, charging, state.copy(inUse = true), now)
            } else {
                a.sliceCheckAt = now + BUSY_CHECK_MS
                decision = PowerPolicy.decide(r, charging, state.copy(soundDevice = a.soundDevice && a.company), now)
            }
        }
        if (a.soundDevice && a.hadCompany && !a.company && r.after == PowerMode.CLOSE && !(r.onlyOnBattery && charging)) {
            decision = PowerPolicy.afterCompany(decision, state, maxOf(a.aloneSince, idleSince) + DEVICE_ALONE_MS, now)
        }

        if (decision.level != Level.CLOSED) {
            a.closeDueAt = 0L
            setLevel(a, decision.level)
            return listOfNotNull(
                decision.recheckAt,
                a.busyUntil.takeIf { it > now },
                a.sliceCheckAt.takeIf { decision.level == Level.SLICED },
                a.askDeviceAt.takeIf { it > 0L },
                a.leftoverCheckAt.takeIf { a.windowless && it > now },
            ).minOrNull()?.minus(now)
        }
        val uptime = SystemClock.uptimeMillis()
        if (a.closeDueAt == 0L) a.closeDueAt = uptime
        val left = a.closeDueAt + CLOSE_ARM_MS - uptime
        if (left > 0) return left
        a.closeDueAt = 0L
        Log.i(TAG, "battery: closing $a")
        setLevel(a, Level.NORMAL)
        if (a.windowless) return end(a, Closing.TERMINATED)
        for (w in a.windows) NativeBridge.nativeCloseWindows(w.id)
        return startClosing(a, Closing.ASKED)
    }

    private fun end(a: App, how: Closing): Long {
        Log.i(TAG, "battery: ending $a (${how.name.lowercase()})")
        NativeBridge.nativeAppSignal(a.roots, a.sids, if (how == Closing.TERMINATED) TERMINATE else KILL)
        return startClosing(a, how)
    }

    private fun startClosing(a: App, step: Closing): Long {
        a.closing = step
        a.closingUntil = SystemClock.uptimeMillis() + step.waitMs
        return step.waitMs
    }

    /** [a] is still there. */
    private fun continueClosing(a: App, step: Closing): Long? {
        val left = a.closingUntil - SystemClock.uptimeMillis()
        if (left > 0) return left
        // A sound device without its window has nothing to ask or to lose.
        val mayEnd = rulesOf(a).forceClose || (step == Closing.ASKED && a.windowless && a.soundDevice)
        if (step == Closing.KILLED || !mayEnd) {
            // Likely a question about unsaved work: it waits for the user.
            Log.i(TAG, "battery: $a didn't close")
            a.closing = null
            a.refusedClose = true
            return step(a) ?: 0L
        }
        return end(a, if (step == Closing.ASKED) Closing.TERMINATED else Closing.KILLED)
    }

    private fun setLevel(a: App, level: Level) {
        val old = a.level
        if (old == level) return
        a.level = level
        a.slicer?.cancel(false)
        a.slicer = null
        // Running again first, at full speed a moment later.
        if (old >= Level.SLICED && level != Level.PAUSED) NativeBridge.nativeAppSignal(a.roots, a.sids, RESUME)
        for (w in a.watches) runCatching { w.close() }
        a.watches = emptyList()
        if (level == Level.PAUSED) {
            // First, so that nothing slips in between.
            a.watches = watch(a)
            NativeBridge.nativeAppSignal(a.roots, a.sids, PAUSE)
            return
        }
        val throttled = level == Level.SLOW || level == Level.SLICED
        if (throttled != a.throttled) {
            a.throttled = throttled
            NativeBridge.nativeAppThrottle(a.roots, a.sids, throttled)
        }
        if (level == Level.SLICED) slice(a, run = false)
    }

    private fun slice(a: App, run: Boolean) {
        if (a.level != Level.SLICED) return
        NativeBridge.nativeAppSignal(a.roots, a.sids, if (run) RESUME else PAUSE)
        val ms = if (run) PowerPolicy.SLICE_RUN_MS else PowerPolicy.SLICE_MS - PowerPolicy.SLICE_RUN_MS
        a.slicer = executor.schedule({ slice(a, !run) }, ms, TimeUnit.MILLISECONDS)
    }

    /** Wake [a] when another program starts a second copy of it (a link for
     *  a browser) or calls it on the session bus: both wait for its answer. */
    private fun watch(a: App): List<Closeable> {
        val out = ArrayList<Closeable>()
        for (program in a.programs) {
            val observer = object : FileObserver(File(program), OPEN) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and OPEN != 0) executor.execute { wake(a) }
                }
            }
            observer.startWatching()
            out += Closeable { observer.stopWatching() }
        }
        runCatching { SessionBus.watchCalls(a.installId, a.pids) { executor.execute { wake(a) } } }
            .onFailure { Log.w(TAG, "battery: calls to $a go unnoticed", it) }
            .getOrNull()?.let { out += it }
        return out
    }

    /** Find out what [a] is made of, right before it stops running freely. */
    private fun describe(a: App, now: Long) {
        val lines = NativeBridge.nativeAppDescribe(a.roots, a.sids).orEmpty().lines()
        fun values(key: String) = lines.filter { it.startsWith("$key ") }.map { it.substring(key.length + 1) }
        a.pids = values("pid").mapNotNullTo(HashSet()) { it.toIntOrNull() }
        a.programs = values("program")
        val known = now < a.noDeviceUntil && a.noDevice.containsAll(a.pids)
        if ("pipewire" in lines && !known && (!a.soundDevice || a.askDeviceAt in 1..now)) {
            val offers = SoundDevices.offeredBy(app, a.installId, a.pids)
            // Unknown counts as one: pausing it would hang other apps' sound.
            a.soundDevice = offers ?: true
            a.askDeviceAt = if (offers == null) now + BUSY_CHECK_MS else 0L
            if (offers == false) {
                a.noDevice = a.pids
                a.noDeviceUntil = now + NO_DEVICE_MS
            }
            followSoundDevice(a, now)
        }
    }

    private fun followSoundDevice(a: App, now: Long) {
        if (!a.soundDevice) return
        a.company = a.installId in shells ||
            apps.any { it !== a && !it.soundDevice && it.windows.isNotEmpty() && it.installId == a.installId }
        if (a.company) a.hadCompany = true
        if (a.company) a.aloneSince = 0L else if (a.aloneSince == 0L) a.aloneSince = now
    }

    private fun busy(a: App): Boolean {
        val file = NativeBridge.nativeAppBusyFile(a.roots, a.sids)
        if (file != null && a.busyAt == 0L) Log.i(TAG, "battery: $a is busy with ${file.substringAfter("/rootfs")}")
        return file != null || servesX11Paste(a)
    }

    /** X11 programs paste straight from each other, unseen by TAWC: the
     *  clipboard's owner runs while another X11 program is on screen. */
    private fun servesX11Paste(a: App): Boolean =
        a.windows.any { it.x11 } && apps.any { it !== a && it.windows.any { w -> w.x11 && w.visible } } &&
            NativeBridge.nativeX11ClipboardOwner() in a.pids

    private fun limitFrameRate(a: App, on: Boolean) {
        for (w in a.windows) if (w.visible) NativeBridge.setHalfFrameRate(w.id, on)
    }

    private fun supported(installId: String) = supported.getOrPut(installId) {
        InstallationStore(app).load(installId)?.method == TawcrootMethod.KEY
    }

    private fun rulesOf(a: App): BatteryRules {
        val all = a.windows.map { it.installId to it.entryId }.distinct().map { key -> rules.getOrPut(key) { load(key) } }
        return BatteryRules.lightest(all.filter { it.own }.ifEmpty { all }.map { it.rules })
    }

    private fun load(key: Pair<String, String>): Rules {
        val (installId, entryId) = key
        val entry = LauncherStore(app).load(installId)?.fields(entryId)?.battery
        return Rules(entry != null, BatteryRules.of(entry, InstallationStore(app).load(installId)?.battery))
    }
}
