package me.phie.tawc.update

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.phie.tawc.BuildConfig
import me.phie.tawc.Settings
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Whether there is a newer TAWC (notes/apk-install.md "TAWC's own updates").
 * It only asks what the newest one is, when TAWC's home opens; getting it is
 * up to the user ([me.phie.tawc.apk.InstallApkActivity]).
 */
object Updates {
    private const val TAG = "tawc"
    private const val LATEST = "https://api.github.com/repos/blchinezu/tawc/releases/latest"
    private const val PREFS = "updates"

    /** GitHub's last answer and its name for it: asking again costs it nothing when nothing changed. */
    private const val ANSWER = "answer"
    private const val ETAG = "etag"
    private const val DISMISSED = "dismissed"
    private const val INSTALLING = "installing"

    /** In a TAWC that stays open. */
    private const val AGAIN_MS = 12 * 3_600_000L
    private const val TIMEOUT_MS = 15_000
    private const val ANSWER_MAX = 1 shl 20

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val newest = MutableStateFlow<Release?>(null)

    /** A newer TAWC than this one; stays known without a network. */
    val found: StateFlow<Release?> = newest.asStateFlow()

    private val shown = MutableStateFlow<Release?>(null)

    /** The same, unless the user put it away. */
    val offered: StateFlow<Release?> = shown.asStateFlow()

    @Volatile
    private var askedAt = 0L

    /** Development builds have no releases. */
    val exist: Boolean get() = BuildConfig.APPLICATION_ID == "me.phie.tawc"

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** TAWC's home is in front. */
    fun onHome() {
        if (!exist || !Settings.checkForUpdates) return publish()
        val now = System.currentTimeMillis()
        if (askedAt != 0L && now - askedAt < AGAIN_MS) return
        askedAt = now
        scope.launch {
            publish()
            // Without a network: at the next opening.
            runCatching { check() }.onFailure {
                askedAt = 0
                Log.d(TAG, "updates: ${it.message}")
            }
        }
    }

    /** Asks now. The newer TAWC, or null when this one is the newest. Blocking. */
    fun check(): Release? {
        val conn = URL(LATEST).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "TAWC")
            if (prefs.contains(ANSWER)) prefs.getString(ETAG, null)?.let { conn.setRequestProperty("If-None-Match", it) }
            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {}
                HttpURLConnection.HTTP_OK -> {
                    val text = conn.inputStream.use { it.readUpTo(ANSWER_MAX) }.decodeToString()
                    if (Release.parse(text) == null) throw IOException("no release in GitHub's answer")
                    prefs.edit { putString(ANSWER, text).putString(ETAG, conn.getHeaderField("ETag")) }
                }
                else -> throw IOException("GitHub answered $code")
            }
        } finally {
            conn.disconnect()
        }
        publish()
        return found.value
    }

    private fun java.io.InputStream.readUpTo(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > max) throw IOException("GitHub's answer is too long")
        }
    }

    private fun publish() {
        val known = if (!exist) null else prefs.getString(ANSWER, null)?.let(Release::parse)
        val newer = known?.takeIf { Release.isNewer(it.version, BuildConfig.VERSION_NAME) }
        newest.value = newer
        shown.value = newer?.takeIf { Settings.checkForUpdates && it.version != prefs.getString(DISMISSED, null) }
    }

    /** Not this one: the next is offered again. */
    fun dismiss(release: Release) {
        prefs.edit { putString(DISMISSED, release.version) }
        publish()
    }

    /** The setting changed. */
    fun onSetting() {
        askedAt = 0
        onHome()
    }

    /** This TAWC is the one being replaced. */
    @Volatile
    private var ending = false

    /** TAWC is about to be replaced by [version]. */
    fun installing(version: String) {
        ending = true
        prefs.edit(commit = true) { putString(INSTALLING, version) }
    }

    /** It wasn't after all. */
    fun notInstalled() {
        ending = false
        prefs.edit { remove(INSTALLING) }
    }

    /** The version that was installed over TAWC just now, once. */
    fun takeInstalled(): String? {
        if (ending) return null
        val version = prefs.getString(INSTALLING, null) ?: return null
        prefs.edit { remove(INSTALLING) }
        return version.takeIf { it == BuildConfig.VERSION_NAME }?.let { Release.number(it) ?: it }
    }
}
