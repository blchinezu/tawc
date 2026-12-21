package me.phie.tawc.lock

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry

/**
 * The lock's screen for [DistroLock.runWhenUnlocked]: invisible over the
 * launching screen (or a home screen icon), it runs the waiting start
 * when a program of the distro turns out to run, or after the user
 * unlocks it; on a cancel the start is dropped.
 */
class UnlockActivity : AppCompatActivity() {

    private var token = 0
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = intent.getIntExtra(EXTRA_TOKEN, 0)
        val id = intent.getStringExtra(EXTRA_ID)
        // Recreated after the process died: the start went with it.
        val inst = id?.takeIf { savedInstanceState == null && Installation.isValidId(it) }
            ?.let { InstallationStore(this).load(it) }
        if (inst == null) {
            finishWith(false, null)
            return
        }
        lifecycleScope.launch {
            if (withContext(Dispatchers.IO) { DistroLock.hasPrograms(applicationContext, inst) }) {
                finishWith(true, inst.id)
                return@launch
            }
            val title = getString(R.string.lock_prompt_title, DistroRegistry.displayLabel(inst))
            DistroLock.authenticate(this@UnlockActivity, title) { ok -> finishWith(ok, inst.id) }
        }
    }

    private fun finishWith(ok: Boolean, id: String?) {
        if (done) return
        done = true
        val action = DistroLock.take(token)
        if (ok && id != null) {
            DistroLock.grant(id)
            action?.invoke()
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!done) {
            done = true
            DistroLock.take(token)
        }
    }

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_TOKEN = "token"

        fun intent(context: Context, installId: String, token: Int): Intent =
            Intent(context, UnlockActivity::class.java)
                .putExtra(EXTRA_ID, installId)
                .putExtra(EXTRA_TOKEN, token)
    }
}
