package me.phie.tawc.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.notify.Fix
import me.phie.tawc.notify.Locator
import me.phie.tawc.shortcuts.GlobalShortcuts
import me.phie.tawc.shortcuts.KeysStore
import me.phie.tawc.shortcuts.Questions
import java.util.concurrent.Executors

/**
 * Tells Linux programs where the phone is (notes/location.md): those the
 * user allowed it once, and only while a window of theirs is on the
 * screen. Android is asked for nothing otherwise, so neither GPS nor
 * anything else runs for a program in the background.
 */
internal object PhoneLocation {
    private const val TAG = "tawc"
    /** A position this old still does for the first answer. */
    private const val FRESH_MS = 30_000L
    private const val EXACT_MS = 1_000L
    private const val ROUGH_MS = 10_000L
    private const val SAY_MS = 30_000L

    val PERMISSIONS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    private class Live(val context: Context, val installId: String, val session: Locator.Session)

    private data class Want(val providers: List<String>, val exact: Boolean)

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-location").apply { isDaemon = true } }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    // All on [executor].
    private val live = ArrayList<Live>()
    /** Those of [live] that are on the screen. */
    private var shown = emptyList<Live>()
    private var windows: Job? = null
    private var want: Want? = null
    private var last: Pair<Fix, Long>? = null
    private var saidAt = -SAY_MS
    /** The questions that are up, by distro and program, and who waits for the answer. */
    private val asked = HashMap<Pair<String, String>, ArrayList<(Boolean?) -> Unit>>()

    private val listener = LocationListenerCompat { location ->
        val fix = fixOf(location)
        val providers = want?.providers?.size ?: 0
        if (providers == 1 || (providers > 1 && counts(last?.first, fix))) {
            last = fix to SystemClock.elapsedRealtime()
            for (l in shown) l.session.moved(fix)
        }
    }

    /** Approximate will do: it is the user's choice in Android's question. */
    fun permitted(context: Context): Boolean = PERMISSIONS.any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** For the portal of [installId]. */
    fun locator(context: Context, installId: String): Locator = object : Locator {
        override fun ask(session: Locator.Session, answer: (Boolean?) -> Unit) = executor.execute { ask(context, installId, session, answer) }

        override fun start(session: Locator.Session) = executor.execute {
            live += Live(context, installId, session)
            follow()
        }

        override fun closed(session: Locator.Session) = executor.execute {
            if (live.removeIf { it.session === session }) follow()
        }
    }

    /** The user took back what [program] was allowed. */
    fun takenBack(installId: String, program: String) = executor.execute {
        live.filter { it.installId == installId && it.session.program == program }.forEach { it.session.ended() }
    }

    /** Android allows it no more, and doesn't ask either. */
    fun sayNotPermitted(context: Context) = executor.execute { say(context, R.string.location_not_permitted) }

    private fun ask(context: Context, installId: String, session: Locator.Session, answer: (Boolean?) -> Unit) {
        val program = session.program ?: run {
            GlobalShortcuts.unknown(session.pid)
            return answer(null)
        }
        val allowed = KeysStore.of(context, installId).load().of(program).location
        if (allowed == false) return answer(false)
        if (allowed == true && permitted(context)) return answer(ready(context))
        // Chromium asks again when a site wants it more exactly.
        val key = installId to program
        asked[key]?.let { waiting ->
            waiting += answer
            return
        }
        asked[key] = arrayListOf(answer)
        Questions.ask(context, Questions.Location(installId, program, nameOf(context, installId, session.pid, program), allowed == true)) { yes ->
            executor.execute {
                val now = if (yes == true) ready(context) else yes
                asked.remove(key)?.forEach { it(now) }
            }
        }
    }

    private fun ready(context: Context): Boolean? {
        if (manager(context)?.let(LocationManagerCompat::isLocationEnabled) == true) return true
        say(context, R.string.location_off)
        return null
    }

    private fun say(context: Context, text: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - saidAt < SAY_MS) return
        saidAt = now
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    /** For people: its tile's name. A browser's window may have that of a website. */
    private fun nameOf(context: Context, installId: String, pid: Int, program: String): String = runCatching {
        InstallationStore(context).load(installId)?.let { LauncherEntry.list(context, it) }
            ?.firstOrNull { it.source == LauncherEntry.Source.DESKTOP && GlobalShortcuts.programOf(it.exec) == program }?.name?.ifEmpty { null }
    }.getOrNull() ?: GlobalShortcuts.nameOf(context, pid, program)

    private fun manager(context: Context): LocationManager? = context.getSystemService(LocationManager::class.java)

    /** [live] changed. */
    private fun follow() {
        windows?.cancel()
        windows = null
        update(NativeBridge.openWindows())
        if (live.isNotEmpty()) windows = NativeBridge.openWindowsFlow()?.let { flow -> scope.launch { flow.collect(::update) } }
    }

    private fun update(open: List<OpenWindow>) {
        val before = shown
        shown = live.filter { onScreen(it.session.pid, it.installId, open) }
        val manager = (shown.firstOrNull() ?: before.firstOrNull())?.let { manager(it.context) } ?: return
        val exact = shown.any { it.session.exact }
        val next = if (shown.isEmpty()) null else Want(providers(manager, exact), exact)
        if (next != want) {
            want = next
            request(manager)
        }
        val new = shown.filter { it !in before }
        if (new.isEmpty()) return
        val fix = last?.takeIf { SystemClock.elapsedRealtime() - it.second < FRESH_MS }?.first ?: known(manager) ?: return
        for (l in new) l.session.moved(fix)
    }

    @SuppressLint("MissingPermission")
    private fun request(manager: LocationManager) {
        runCatching { LocationManagerCompat.removeUpdates(manager, listener) }
        val w = want ?: return
        val request = LocationRequestCompat.Builder(if (w.exact) EXACT_MS else ROUGH_MS)
            .setQuality(if (w.exact) LocationRequestCompat.QUALITY_HIGH_ACCURACY else LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY)
            .build()
        for (p in w.providers) {
            runCatching { LocationManagerCompat.requestLocationUpdates(manager, p, request, executor, listener) }
                .onFailure { Log.w(TAG, "location: $p: ${it.message}") }
        }
    }

    /** What Android found out a moment ago, for whomever. */
    @SuppressLint("MissingPermission")
    private fun known(manager: LocationManager): Fix? = manager.allProviders
        .mapNotNull { p -> runCatching { manager.getLastKnownLocation(p) }.getOrNull() }
        .filter { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < FRESH_MS * 1_000_000 }
        .maxByOrNull { it.elapsedRealtimeNanos }?.let(::fixOf)

    private fun providers(manager: LocationManager, exact: Boolean): List<String> =
        choose(manager.allProviders, exact, Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)

    /** The ones of [all] to ask. Android 12 and newer put them together themselves ([fused]). */
    internal fun choose(all: List<String>, exact: Boolean, fused: Boolean): List<String> {
        if (fused && FUSED in all) return listOf(FUSED)
        val network = LocationManager.NETWORK_PROVIDER in all
        return listOfNotNull(
            LocationManager.NETWORK_PROVIDER.takeIf { network },
            LocationManager.GPS_PROVIDER.takeIf { it in all && (exact || !network) },
        )
    }

    /** Whether the process [pid] of [installId] has a window on the screen; any of its distro's if it has none that is known. */
    internal fun onScreen(pid: Int, installId: String, windows: List<OpenWindow>): Boolean {
        val own = windows.filter { pid > 0 && it.pid == pid }
        return own.ifEmpty { windows.filter { it.installId == installId } }.any { it.visible }
    }

    /** With two providers a rough position would take turns with the exact one. */
    internal fun counts(last: Fix?, new: Fix): Boolean =
        last == null || new.timeMs - last.timeMs > WORSE_AFTER_MS || (new.accuracy ?: Double.MAX_VALUE) <= (last.accuracy ?: Double.MAX_VALUE) * 2

    private fun fixOf(l: Location) = Fix(
        l.latitude, l.longitude,
        accuracy = if (l.hasAccuracy()) l.accuracy.toDouble() else null,
        altitude = if (l.hasAltitude()) l.altitude else null,
        speed = if (l.hasSpeed()) l.speed.toDouble() else null,
        heading = if (l.hasBearing()) l.bearing.toDouble() else null,
        timeMs = l.time,
    )

    private const val WORSE_AFTER_MS = 10_000L
    /** [LocationManager.FUSED_PROVIDER], which Android 11 doesn't have. */
    private const val FUSED = "fused"
}
