package me.phie.tawc.apk

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.phie.tawc.MainActivity
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.Screens
import me.phie.tawc.debloat.AdbSetup
import me.phie.tawc.install.Distros
import me.phie.tawc.install.Installation
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.pages.Route
import me.phie.tawc.pages.isTerminalReady
import me.phie.tawc.ui.DialogHostActivity
import me.phie.tawc.ui.Sheet
import me.phie.tawc.update.Updates
import java.io.File

/**
 * Asks about an app and installs it ([InstallJob], notes/apk-install.md).
 * Other apps reach it through the alias `.OpenApk`, with a file they may
 * read; paths and TAWC's own update count only from TAWC itself, which names
 * this class.
 */
class InstallApkActivity : DialogHostActivity(), InstallView.Actions {
    private var job: InstallJob? = null
    private val waiting = ArrayDeque<InstallJob.Source>()
    private var sheet: Sheet? = null
    private var following: Job? = null

    /** Android's file picker is open. */
    private var picking = false
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        picking = false
        if (uri != null) waiting += InstallJob.Source.Content(uri)
        next()
    }

    /** The distro whose connection is being set up. */
    private var chosen: Installation? = null
    private lateinit var setup: AdbSetup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setup = AdbSetup(this, { chosen!! }, cancelled = { job?.setupCancelled() }, ready = { chosen?.let { job?.install(it) } })
        if (savedInstanceState != null) {
            picking = savedInstanceState.getBoolean(STATE_PICKING)
            if (picking) return
            // With a new process the copy is gone, and mostly the right to read it again.
            val old = InstallJob.of(savedInstanceState.getInt(STATE_JOB)) ?: return finish()
            return follow(old)
        }
        if (isOwn && intent.getBooleanExtra(EXTRA_PICK, false)) return pick()
        waiting += sources()
        next()
    }

    private fun pick() {
        picking = true
        // The bundles have no type Android knows.
        runCatching { picker.launch(arrayOf("*/*")) }.onFailure {
            Toast.makeText(this, R.string.set_no_picker, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** TAWC itself asks: other apps only reach the alias. */
    private val isOwn: Boolean get() = intent.component?.className == InstallApkActivity::class.java.name

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PICKING, picking)
        job?.let { outState.putInt(STATE_JOB, it.id) }
    }

    private fun sources(): List<InstallJob.Source> {
        if (isOwn) {
            if (intent.getBooleanExtra(EXTRA_UPDATE, false)) return listOfNotNull(Updates.found.value?.let { InstallJob.Source.Update(it) })
            intent.getStringArrayExtra(EXTRA_FILES)?.let { all -> return all.map { InstallJob.Source.OnDisk(File(it)) } }
        }
        val uri = intent.data ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        // TAWC could read more than whoever sent a file:// address.
        return listOfNotNull(uri?.takeIf { it.scheme == "content" }?.let { InstallJob.Source.Content(it) })
    }

    private fun next() {
        val source = waiting.removeFirstOrNull() ?: return finish()
        follow(InstallJob.start(this, source))
    }

    private fun follow(new: InstallJob) {
        job = new
        val view = InstallView(this, this)
        val shown = Sheet(this, getString(if (new.update != null) R.string.apk_title_update else R.string.apk_title))
        sheet = shown.add(view.root)
        shown.onClosed = { if (sheet === shown) close() }
        following?.cancel()
        following = lifecycleScope.launch { new.state.collect { s -> render(new, view, shown, s) } }
    }

    override fun onStart() {
        super.onStart()
        job?.look()
    }

    private fun render(job: InstallJob, view: InstallView, shown: Sheet, s: InstallJob.State) {
        if (s is InstallJob.State.Closed) return
        if (s is InstallJob.State.Setup) {
            chosen = s.inst
            return setup.show()
        }
        val opens = s is InstallJob.State.Installed && !job.isTawc && launcher() != null
        view.show(InstallView.About(job.title, job.info, job.update, job.size, job.isTawc, opens), s)
        if (!shown.isShowing) shown.show()
    }

    private fun launcher(): Intent? = job?.info?.pkg?.let(packageManager::getLaunchIntentForPackage)

    // ---- its buttons --------------------------------------------------------

    override fun install() {
        val job = job ?: return
        val inst = InstallJob.adbDistro(this) ?: return job.look()
        // The unlock screen is over this one: the answer comes back here.
        DistroLock.runWhenUnlocked(this, inst) { job.install(inst) }
    }

    override fun installByAndroid() = job?.installByAndroid() ?: Unit

    override fun getAdb() {
        val all = Distros.now(this).filter(::isTerminalReady)
        val into = all.firstOrNull { it.id == OpenDistro.resolve(all)?.id } ?: all.firstOrNull()
        val route = if (into != null) Route(Route.Kind.INSTALL_APPS, into.id, "android-debloater") else Route(Route.Kind.SETUP)
        Screens.start(this, MainActivity.pageIntent(this, route).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        close()
    }

    override fun uninstallOld() {
        val pkg = job?.info?.pkg ?: return
        @Suppress("DEPRECATION")
        val ask = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", pkg, null))
        runCatching { startActivity(ask) }.onFailure {
            Log.w("tawc", "install: Android can't uninstall $pkg", it)
            Toast.makeText(this, R.string.apk_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun openApp() {
        launcher()?.let { runCatching { startActivity(it) } }
        close()
    }

    override fun cancel() {
        job?.close()
        close()
    }

    /** This one is over, or goes on by itself; then the next. */
    override fun close() {
        val shown = sheet
        sheet = null
        following?.cancel()
        shown?.close()
        job?.leave()
        job = null
        next()
    }

    override fun onDestroy() {
        super.onDestroy()
        val shown = sheet
        sheet = null
        shown?.close()
        if (isFinishing) job?.leave()
    }

    companion object {
        private const val EXTRA_FILES = "files"
        private const val EXTRA_UPDATE = "update"
        private const val EXTRA_PICK = "pick"
        private const val STATE_JOB = "job"
        private const val STATE_PICKING = "picking"

        /** Lets the user choose a file first. */
        fun pick(context: Context): Intent = Intent(context, InstallApkActivity::class.java).putExtra(EXTRA_PICK, true)

        fun ofFiles(context: Context, files: List<File>): Intent =
            Intent(context, InstallApkActivity::class.java).putExtra(EXTRA_FILES, files.map { it.path }.toTypedArray())

        /** [Updates.found]. */
        fun ofUpdate(context: Context): Intent = Intent(context, InstallApkActivity::class.java).putExtra(EXTRA_UPDATE, true)
    }
}
