package me.phie.tawc.syncthing

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LaunchErrorActivity
import me.phie.tawc.launcher.LauncherEntry

/**
 * Opens a distro's Syncthing page (notes/syncthing.md): transparent,
 * alive only while it starts Syncthing and hands the browser a link, so
 * the browser always starts from a visible TAWC screen.
 *
 * Every way in passes the tile's gates first ([EntryLauncher.launch]:
 * the distro lock, ZeroTier), which then start this again with
 * [EXTRA_GATED]. Without an install id (the notification), it opens the
 * one running Syncthing, or asks which.
 */
class SyncthingActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val id = intent.getStringExtra(EXTRA_INSTALL_ID)
        when {
            id == null -> chooseRunning()
            !intent.getBooleanExtra(EXTRA_GATED, false) -> throughGates(id)
            else -> open(id)
        }
    }

    private fun chooseRunning() {
        val running = Syncthing.running.value
        when (running.size) {
            0 -> finish()
            1 -> throughGates(running[0].installId)
            else -> MaterialAlertDialogBuilder(this)
                .setTitle(R.string.syncthing_choose)
                .setItems(running.map { it.label }.toTypedArray()) { _, which -> throughGates(running[which].installId) }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    private fun throughGates(id: String) {
        lifecycleScope.launch {
            val inst = withContext(Dispatchers.IO) { load(id) }
            if (inst != null) {
                EntryLauncher.launch(applicationContext, inst, LauncherEntry.builtin(applicationContext, LauncherEntry.Builtin.SYNCTHING))
            }
            finish()
        }
    }

    private fun open(id: String) {
        lifecycleScope.launch {
            val inst = withContext(Dispatchers.IO) { load(id) }
            if (inst == null) {
                finish()
                return@launch
            }
            val label = DistroRegistry.displayLabel(inst)
            val progress = if (Syncthing.isRunning(id)) null else {
                MaterialAlertDialogBuilder(this@SyncthingActivity)
                    .setMessage(getString(R.string.syncthing_starting, label))
                    .setNegativeButton(R.string.action_cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            }
            val started = !Syncthing.isRunning(id)
            val result = withContext(Dispatchers.IO) { runCatching { Syncthing.ensureRunning(inst) } }
            progress?.dismiss()
            // Cancelled: Syncthing goes on starting, the page stays shut.
            if (isFinishing) return@launch
            val gui = result.getOrElse { e ->
                Log.w(TAG, "syncthing: start in $id failed: ${e.message}")
                fail(e)
                return@launch
            }
            val page = withContext(Dispatchers.IO) { SyncthingPage.target(applicationContext, inst, gui, started) { pageUrl(gui) } }
            if (page != null) {
                val inBrowser = intent.getBooleanExtra(EXTRA_IN_BROWSER, false)
                val beside = intent.getBooleanExtra(EXTRA_BESIDE, false)
                EntryLauncher.launch(
                    applicationContext, page.inst, page.entry, login = page.login, inBrowser = inBrowser, beside = beside,
                )?.join()
            } else if (!openInAndroid(withContext(Dispatchers.IO) { pageUrl(gui) })) {
                LaunchErrorActivity.start(this@SyncthingActivity, getString(R.string.syncthing_failed_title), getString(R.string.syncthing_no_browser))
            }
            finish()
        }
    }

    private fun load(id: String): Installation? =
        if (Installation.isValidId(id)) InstallationStore(applicationContext).load(id)?.takeIf { it.state == Installation.State.READY } else null

    private fun fail(e: Throwable) {
        val log = (e as? Syncthing.StartException)?.log.orEmpty()
        val message = listOf(e.message.orEmpty(), log).filter { it.isNotBlank() }.joinToString("\n\n")
        LaunchErrorActivity.start(this, getString(R.string.syncthing_failed_title), message)
        finish()
    }

    /** The page, logged in through a one-time link when Syncthing has a password (it does when TAWC set it up). */
    private fun pageUrl(gui: SyncthingConfig.Gui): String {
        val key = gui.apiKey
        if (!gui.auth || key == null || gui.tls) return gui.baseUrl
        return LoginTrampoline.open(gui.baseUrl) { Syncthing.loginToken(gui) }
    }

    /**
     * Android's default browser, where no distro has one for the page
     * ([SyncthingPage]). Never TAWC's own link handler: that is on only
     * while a Linux browser is set, and one that can't be reached now must
     * not swallow the link.
     */
    private fun openInAndroid(url: String): Boolean {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val handler = packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        if (handler?.packageName == packageName) {
            val other = packageManager.queryIntentActivities(view, PackageManager.MATCH_ALL)
                .firstOrNull { it.activityInfo.packageName != packageName }?.activityInfo ?: return false
            view.setClassName(other.packageName, other.name)
        }
        return try {
            startActivity(view)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    companion object {
        private const val TAG = "tawc"
        private const val EXTRA_INSTALL_ID = "installId"
        private const val EXTRA_GATED = "gated"
        private const val EXTRA_IN_BROWSER = "inBrowser"
        private const val EXTRA_BESIDE = "beside"

        /** Open [installId]'s Syncthing through the tile's gates; null: the running one (or ask). */
        fun intent(context: Context, installId: String?): Intent =
            Intent(context, SyncthingActivity::class.java).apply {
                if (installId != null) putExtra(EXTRA_INSTALL_ID, installId)
            }

        /** After the gates; [inBrowser] and [beside] as in [EntryLauncher.launch]. */
        internal fun gatedIntent(context: Context, installId: String, inBrowser: Boolean, beside: Boolean): Intent =
            intent(context, installId).putExtra(EXTRA_GATED, true)
                .putExtra(EXTRA_IN_BROWSER, inBrowser).putExtra(EXTRA_BESIDE, beside)
    }
}
