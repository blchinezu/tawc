package me.phie.tawc.session

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.camera.CameraServer
import java.lang.ref.WeakReference

/**
 * The microphone and the cameras while Linux apps record from them
 * (notes/session-service.md "Microphone and camera"). Two jobs:
 *
 * - Ask for Android's permission when a Linux app first records, over
 *   whatever TAWC screen is up. Until then the app gets silence or black
 *   frames, afterwards the real thing without starting over.
 * - Have [SessionService] carry the matching foreground types, without
 *   which Android silences the microphone and takes the camera away as
 *   soon as TAWC leaves the screen.
 *
 * [begin] and [end] come from any thread, the rest runs on the main one.
 */
internal object Capture {
    enum class Kind(val permission: String) {
        MICROPHONE(Manifest.permission.RECORD_AUDIO),
        CAMERA(Manifest.permission.CAMERA),
    }

    private const val REQUEST = 7001
    /** A stream this short isn't worth a question. */
    private const val ASK_AFTER_MS = 500L
    /**
     * The types outlive a recording by this much: Android gives them only
     * to an app on screen, and a call that reopens its microphone in the
     * background would lose it.
     */
    private const val LINGER_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private val uses = IntArray(Kind.entries.size)
    private lateinit var app: Context

    private val asks = CaptureAsks()
    private val held = HashSet<Kind>()
    private var resumed: WeakReference<Activity>? = null

    /** A TAWC screen is in front, so Android grants the foreground types. */
    val onScreen: Boolean get() = resumed?.get() != null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Some Linux app records right now. */
    val recording: Boolean get() = synchronized(uses) { uses.any { it > 0 } }

    /** A Linux app started recording. Pair with [end]. */
    fun begin(kind: Kind) {
        if (synchronized(uses) { uses[kind.ordinal]++ } > 0) return
        me.phie.tawc.battery.AppPower.useChanged()
        main.post {
            asks.began(kind)
            held += kind
            SessionService.captureChanged()
        }
        main.postDelayed(::update, ASK_AFTER_MS)
    }

    fun end(kind: Kind) {
        if (synchronized(uses) { --uses[kind.ordinal] } > 0) return
        me.phie.tawc.battery.AppPower.useChanged()
        main.postDelayed({
            if (!inUse(kind)) {
                held -= kind
                update()
            }
        }, LINGER_MS)
    }

    /** The settings changed. */
    fun refresh() {
        main.post(::update)
    }

    fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
        asks.answered(::permitted, activity::rationale)?.let(::turnOff)
        update()
        // An app that started in the background, or the next question.
        main.postDelayed(::update, ASK_AFTER_MS)
    }

    fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    /** What [SessionService] should add to its foreground type now. */
    fun foregroundTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        var types = 0
        for (kind in held) {
            if (!enabled(kind) || !permitted(kind)) continue
            types = types or when (kind) {
                Kind.MICROPHONE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                Kind.CAMERA -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        }
        return types
    }

    private fun update() {
        SessionService.captureChanged()
        val activity = resumed?.get() ?: return
        val missing = Kind.entries.filter { inUse(it) && enabled(it) && !permitted(it) }
        val kind = asks.next(missing, activity::rationale) ?: return
        activity.requestPermissions(arrayOf(kind.permission), REQUEST)
    }

    /** Android won't ask again: the setting says so, and is the way back. */
    private fun turnOff(kind: Kind) {
        val text = when (kind) {
            Kind.MICROPHONE -> {
                Settings.micEnabled = false
                R.string.capture_mic_off
            }
            Kind.CAMERA -> {
                Settings.cameraEnabled = false
                CameraServer.refresh(app)
                R.string.capture_camera_off
            }
        }
        Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    private fun inUse(kind: Kind): Boolean = synchronized(uses) { uses[kind.ordinal] > 0 }

    private fun enabled(kind: Kind): Boolean = when (kind) {
        Kind.MICROPHONE -> Settings.micEnabled
        Kind.CAMERA -> Settings.cameraEnabled
    }

    private fun permitted(kind: Kind): Boolean =
        app.checkSelfPermission(kind.permission) == PackageManager.PERMISSION_GRANTED
}

private fun Activity.rationale(kind: Capture.Kind): Boolean = shouldShowRequestPermissionRationale(kind.permission)

/**
 * Which permission to ask for next: one question at a time, and one per
 * recording. Android itself stops asking after the second "Don't allow".
 */
internal class CaptureAsks {
    private val asked = HashSet<Capture.Kind>()
    private var open: Capture.Kind? = null
    private var deniedBefore = false

    /** A new recording may ask again. */
    fun began(kind: Capture.Kind) {
        if (open != kind) asked -= kind
    }

    /** [denied]: Android says the user has refused this once already. */
    fun next(missing: List<Capture.Kind>, denied: (Capture.Kind) -> Boolean): Capture.Kind? {
        if (open != null) return null
        val kind = missing.firstOrNull { it !in asked } ?: return null
        asked += kind
        open = kind
        deniedBefore = denied(kind)
        return kind
    }

    /**
     * The question is off the screen. Returns its permission when that was
     * the refusal after which Android won't ask any more; closing the
     * question without an answer isn't one.
     */
    fun answered(granted: (Capture.Kind) -> Boolean, denied: (Capture.Kind) -> Boolean): Capture.Kind? {
        val kind = open ?: return null
        open = null
        return kind.takeIf { !granted(it) && deniedBefore && !denied(it) }
    }
}
