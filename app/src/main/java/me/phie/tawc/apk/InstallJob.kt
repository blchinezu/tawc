package me.phie.tawc.apk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.Screens
import me.phie.tawc.Settings
import me.phie.tawc.debloat.DebloatLink
import me.phie.tawc.debloat.WirelessDebugging
import me.phie.tawc.install.Downloader
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.session.DistroClose
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import me.phie.tawc.sync.Uplink
import me.phie.tawc.update.Release
import me.phie.tawc.update.Updates
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One app being installed (notes/apk-install.md): copied and read, asked
 * about, then installed over adb ([DebloatLink]) or by Android's own
 * installer. [InstallApkActivity] shows [state]; an install goes on without
 * it. Main thread, but for what says otherwise.
 */
internal class InstallJob private constructor(private val app: Context, private val source: Source) {
    sealed interface Source {
        class Content(val uri: Uri) : Source
        class OnDisk(val file: File) : Source

        /** Downloaded only once the user wants it. */
        class Update(val release: Release) : Source
    }

    /** How it can be installed now. */
    enum class Way { ADB, NO_ADB, NO_WIFI }

    sealed interface State {
        data object Reading : State

        /** [running]: what ends with TAWC, by distro. [metered]: mobile data would be used. */
        class Ask(val way: Way, val running: List<Pair<String, List<String>>>, val metered: Boolean) : State

        /** [percent] under 0: unknown. [stoppable]: it isn't too late. */
        data class Working(val text: String, val percent: Int, val stoppable: Boolean = true) : State

        /** [inst]'s adb isn't paired, or may not switch wireless debugging. */
        class Setup(val inst: Installation) : State

        /** [android]: its own installer could still do it. */
        class Failed(val text: String, val detail: String, val android: Boolean = false) : State

        class Installed(val note: String?) : State

        data object Closed : State
    }

    private class Failure(@StringRes val text: Int, val detail: String = "", val android: Boolean = false) : Exception(detail)

    val id: Int = ids.incrementAndGet()
    val update: Release? = (source as? Source.Update)?.release

    private val _state = MutableStateFlow<State>(State.Reading)
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private val dir = File(folder(app), "$id")

    @Volatile private var stopped = false

    /** Nobody sees [state] anymore. */
    private var left = false

    private var file: ApkFile? = null
    var info: ApkInfo? = null
        private set

    /** What it is called before it could be read. */
    var fileName: String = ""
        private set

    /** Installed all together. */
    val size: Long get() = file?.let { f -> f.parts.sumOf { it.size } + f.obb.sumOf { it.size } } ?: update?.size ?: 0

    val isTawc: Boolean get() = update != null || info?.pkg == app.packageName

    private fun begin() {
        work = scope.launch {
            result(android = false) {
                if (update == null) read { to ->
                    when (source) {
                        is Source.Content -> open(source.uri).use { copy(it, to) }
                        is Source.OnDisk -> {
                            fileName = source.file.name
                            source.file.inputStream().use { copy(it, to) }
                        }
                        is Source.Update -> Unit
                    }
                }
                ask()
            }
        }
    }

    private fun open(uri: Uri): InputStream {
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) fileName = c.getString(0).orEmpty()
            }
        }
        return app.contentResolver.openInputStream(uri) ?: throw IOException("$uri is empty")
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (!stopped) {
            val n = from.read(buffer)
            if (n < 0) return
            to.write(buffer, 0, n)
        }
    }

    /** A copy of its own: whoever has the original could change it after the question. */
    private suspend fun read(get: (OutputStream) -> Unit) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val copy = File(dir, "file")
        if (!copy.isFile) copy.outputStream().use(get)
        ensureActive()
        val apk = try {
            ApkFile.open(copy, ApkInfo.device(app))
        } catch (_: ApkFile.NotAnApp) {
            throw Failure(R.string.apk_not_an_app)
        } catch (e: ApkFile.OtherProcessor) {
            throw Failure(R.string.apk_other_processor, e.has.joinToString())
        }
        file = apk
        info = ApkInfo.read(app, apk.base(dir)) ?: throw Failure(R.string.apk_unreadable)
    }

    /** The question, with how things are now. */
    private suspend fun ask() {
        val metered = update != null && file == null && withContext(Dispatchers.IO) { Uplink.now(app).metered }
        val running = if (!isTawc) emptyList() else withContext(Dispatchers.IO) {
            InstallationStore(app).list().mapNotNull { inst ->
                DistroClose.running(app, inst).takeIf { it.isNotEmpty() }?.let { DistroRegistry.displayLabel(inst) to it }
            }
        }
        val way = withContext(Dispatchers.IO) { way() }
        _state.value = State.Ask(way, running, metered)
    }

    private fun way(): Way = when {
        !WirelessDebugging.hasWifi(app) -> Way.NO_WIFI
        adbDistro(app) == null -> Way.NO_ADB
        else -> Way.ADB
    }

    /** Something may be different now: Wi-Fi, an uninstalled app, a distro with adb. */
    fun look() {
        if (work?.isActive == true) return
        val s = _state.value
        if (s !is State.Ask && !(s is State.Failed && s.android)) return
        work = scope.launch {
            result(android = false) {
                file?.let { f -> info = withContext(Dispatchers.IO) { ApkInfo.read(app, f.base(dir)) } ?: info }
                if (s is State.Ask) ask()
            }
        }
    }

    // --- Over adb ---

    /** Installs it with the adb of [inst], which is open to the user. */
    fun install(inst: Installation) = working {
        fetch()
        val parts = file!!.parts.map(::part)
        val self = isTawc
        try {
            withContext(Dispatchers.IO) {
                DebloatLink.connect(inst) { step -> if (!stopped) _state.value = State.Working(app.getString(step), -1) }
                if (stopped) throw CancellationException()
                val skip = Settings.skipInstallCheck
                val sent = progress(R.string.apk_step_copy, parts.sumOf { it.size })
                val last = {
                    if (stopped) throw CancellationException()
                    _state.value = State.Working(app.getString(if (self) R.string.apk_step_self else R.string.apk_step_install), -1, stoppable = false)
                    if (self) endTawc()
                }
                val error = DebloatLink.install(parts, skip, self, sent, last)
                if (error != null) {
                    if (self) Updates.notInstalled()
                    throw Failure(ApkErrors.text(error), error)
                }
                val obb = file!!.obb.map(::part)
                val note = if (obb.isEmpty()) null else copyObb(obb)
                _state.value = State.Installed(note)
            }
        } catch (e: DebloatLink.PairingNeeded) {
            if (!stopped) _state.value = State.Setup(inst)
        } catch (e: DebloatLink.SwitchNeeded) {
            if (!stopped) _state.value = State.Setup(inst)
        } catch (e: DebloatLink.Problem) {
            if (self) Updates.notInstalled()
            throw Failure(e.text, e.detail, android = true)
        } finally {
            if (_state.value !is State.Setup) closeLink()
        }
    }

    private fun part(p: ApkFile.Part) = DebloatLink.Part(p.name, p.size, p.open)

    /** Any thread. */
    private fun copyObb(obb: List<DebloatLink.Part>): String? = try {
        DebloatLink.copyObb(info!!.pkg, obb, progress(R.string.apk_step_obb, obb.sumOf { it.size }))
    } catch (e: DebloatLink.Problem) {
        app.getString(e.text)
    }?.let { app.getString(R.string.apk_obb_failed, it) }

    /** Android ends TAWC with its update: programs save what they have. */
    private fun endTawc() {
        Updates.installing(info!!.version)
        DistroClose.endPrograms(app, InstallationStore(app).list())
    }

    private fun closeLink() {
        kotlin.concurrent.thread(name = "tawc-install-close") { DebloatLink.close() }
    }

    /** The setup was given up. */
    fun setupCancelled() {
        closeLink()
        work = scope.launch { result(android = false) { ask() } }
    }

    // --- By Android ---

    /** Android asks once more, and Google may look at it. */
    fun installByAndroid() = working {
        fetch()
        val parts = file!!.parts
        val installer = app.packageManager.packageInstaller
        val action = "${app.packageName}.INSTALLED.$id"
        val done = CompletableDeferred<Pair<Int, String>>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    done.complete(status to intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty())
                    return
                }
                val question = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                runCatching { Screens.start(app, question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { done.complete(PackageInstaller.STATUS_FAILURE to it.message.orEmpty()) }
            }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        var session = 0
        try {
            withContext(Dispatchers.IO) {
                val total = parts.sumOf { it.size }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(info!!.pkg)
                params.setSize(total)
                session = installer.createSession(params)
                installer.openSession(session).use { s ->
                    var before = 0L
                    val sent = progress(R.string.apk_step_copy, total)
                    for (p in parts) {
                        s.openWrite(p.name, 0, p.size).use { out ->
                            p.open().use { from -> copy(from, out) }
                            s.fsync(out)
                        }
                        if (stopped) throw CancellationException()
                        before += p.size
                        sent(before)
                    }
                    if (isTawc) Updates.installing(info!!.version)
                    val back = PendingIntent.getBroadcast(
                        app, id, Intent(action).setPackage(app.packageName),
                        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
                    )
                    s.commit(back.intentSender)
                }
            }
            _state.value = State.Working(app.getString(R.string.apk_step_android), -1)
            val (status, message) = done.await()
            session = 0
            if (isTawc) Updates.notInstalled()
            when (status) {
                PackageInstaller.STATUS_SUCCESS -> _state.value = State.Installed(if (file!!.obb.isEmpty()) null else app.getString(R.string.apk_obb_android))
                PackageInstaller.STATUS_FAILURE_ABORTED -> ask()
                else -> throw Failure(ApkErrors.text(message), message)
            }
        } finally {
            app.unregisterReceiver(receiver)
            if (session != 0) runCatching { installer.abandonSession(session) }
        }
    }

    // --- Both ---

    /** TAWC's own update, now that the user wants it. */
    private suspend fun fetch() {
        val release = update ?: return
        if (file != null) return
        val apk = File(dir, "file")
        dir.mkdirs()
        val progress = progress(R.string.apk_step_download, release.size)
        try {
            runInterruptible(Dispatchers.IO) { Downloader.download(release.url, apk) { n, _ -> progress(n) } }
        } catch (e: IOException) {
            throw if (stopped) CancellationException() else Failure(R.string.apk_no_download, e.message.orEmpty())
        }
        val sum = withContext(Dispatchers.IO) { sha256(apk) }
        if (release.sha256.isNotEmpty() && sum != release.sha256) {
            apk.delete()
            throw Failure(R.string.apk_wrong_download)
        }
        read { }
        val got = info!!
        if (got.pkg != app.packageName || got.old?.sameSigner == false) throw Failure(R.string.apk_wrong_download)
    }

    private fun sha256(f: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { from ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Shows how far [total] is; any thread. */
    private fun progress(@StringRes step: Int, total: Long): (Long) -> Unit {
        var shown = -1
        return { n ->
            val percent = if (total <= 0) 0 else (n * 100 / total).toInt()
            if (percent != shown && !stopped) {
                shown = percent
                _state.value = State.Working(app.getString(step, Formatter.formatShortFileSize(app, total)), percent)
            }
        }
    }

    private fun working(block: suspend () -> Unit) {
        if (work?.isActive == true) return
        _state.value = State.Working(app.getString(R.string.debloater_step_connecting), -1)
        work = scope.launch {
            // Android would freeze a TAWC with nothing to show.
            val hold = SessionHolds.acquire(Reason.Command(app.getString(R.string.apk_installing, title)))
            try {
                result(android = true, block)
            } finally {
                hold.release()
            }
            if (left) goodbye()
        }
    }

    val title: String get() = info?.label ?: if (update != null) app.getString(R.string.app_name) else fileName.ifEmpty { app.getString(R.string.apk_app) }

    /** Turns what goes wrong in [block] into a [State]. */
    private suspend fun result(android: Boolean, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            if (!stopped) throw e
        } catch (e: Failure) {
            if (!stopped) _state.value = State.Failed(app.getString(e.text), e.detail, e.android)
        } catch (e: Exception) {
            Log.w(TAG, "install: failed", e)
            val text = if (android) R.string.apk_failed else R.string.apk_no_file
            if (!stopped) _state.value = State.Failed(app.getString(text), e.message.orEmpty(), android)
        }
    }

    /** Given up, or done with: what is left of it goes. */
    fun close() {
        if (_state.value == State.Closed) return
        val busy = _state.value is State.Working
        // Kept for the setup, which nobody ends now.
        if (_state.value is State.Setup) closeLink()
        stopped = true
        _state.value = State.Closed
        jobs.remove(id)
        if (busy) DebloatLink.breakOff()
        val working = work
        work = null
        scope.launch {
            working?.cancel()
            working?.join()
            withContext(Dispatchers.IO) {
                file?.close()
                drop(dir)
            }
        }
    }

    /** Nobody looks anymore: an install goes on and says at the end how it went. */
    fun leave() {
        if (_state.value !is State.Working) return close()
        left = true
        Toast.makeText(app, app.getString(R.string.apk_goes_on, title), Toast.LENGTH_SHORT).show()
    }

    private fun goodbye() {
        when (val s = _state.value) {
            is State.Installed -> Toast.makeText(app, app.getString(R.string.apk_installed, title), Toast.LENGTH_LONG).show()
            is State.Failed -> Toast.makeText(app, app.getString(R.string.apk_not_installed, title, s.text), Toast.LENGTH_LONG).show()
            is State.Setup -> Toast.makeText(app, app.getString(R.string.apk_not_installed, title, app.getString(R.string.apk_needs_setup)), Toast.LENGTH_LONG).show()
            else -> Unit
        }
        close()
    }

    companion object {
        private const val TAG = "tawc"
        private val ids = AtomicInteger()
        private val jobs = ConcurrentHashMap<Int, InstallJob>()
        private var swept = false

        fun start(context: Context, source: Source): InstallJob {
            sweep(context)
            return InstallJob(context.applicationContext, source).also {
                jobs[it.id] = it
                it.begin()
            }
        }

        fun of(id: Int): InstallJob? = jobs[id]

        private fun folder(context: Context) = File(context.cacheDir, "apk-install")

        /** Copies an earlier TAWC left behind. Any thread. */
        @Synchronized
        fun sweep(context: Context) {
            if (swept) return
            swept = true
            folder(context).listFiles()?.forEach(::drop)
        }

        /** [dir] with its files; there is nothing deeper. */
        private fun drop(dir: File) {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }

        /**
         * The distro whose adb installs: a paired one before others, then one
         * that asks nothing before a locked one. Null when none has adb.
         */
        fun adbDistro(context: Context): Installation? {
            val store = InstallationStore(context)
            return store.list()
                .filter { it.state == Installation.State.READY && it.method == TawcrootMethod.KEY && DebloatLink.isInstalled(store.rootfsDir(it.id)) }
                .maxByOrNull { (if (DebloatLink.isPaired(it.id)) 2 else 0) + (if (DistroLock.allows(context, it)) 1 else 0) }
        }
    }
}
