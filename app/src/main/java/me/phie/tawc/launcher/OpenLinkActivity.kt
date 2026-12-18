package me.phie.tawc.launcher

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R

/**
 * Where Android's http(s) links enter: an invisible trampoline that opens
 * the link in the [DefaultBrowser]. Enabled only while one is set.
 *
 * Exported, as any browser's link activity must be, so nothing but the
 * link is read from the intent ([DefaultBrowser.webLink]).
 */
class OpenLinkActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = DefaultBrowser.webLink(intent?.dataString)
        val browser = DefaultBrowser.current
        if (link == null || browser == null) {
            fail(getString(if (link == null) R.string.open_link_bad else R.string.open_link_no_browser))
            return
        }
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                EntryLauncher.find(applicationContext, browser.installId, browser.desktopId)
            }
            when (found) {
                is EntryLauncher.Found.Entry -> {
                    EntryLauncher.launch(applicationContext, found.inst, found.entry, link = link)
                    finish()
                }
                is EntryLauncher.Found.NotReady -> fail(found.message)
                is EntryLauncher.Found.Gone -> {
                    // Otherwise every link ends here, with no tile left to change it on.
                    DefaultBrowser.set(applicationContext, null)
                    fail(getString(R.string.open_link_browser_gone))
                }
            }
        }
    }

    private fun fail(message: String) {
        LaunchErrorActivity.start(this, getString(R.string.open_link_failed_title), message)
        finish()
    }
}
