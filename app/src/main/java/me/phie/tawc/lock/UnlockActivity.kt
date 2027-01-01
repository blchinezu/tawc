package me.phie.tawc.lock

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.ui.DialogHostActivity

/**
 * The lock's screen for [DistroLock.runWhenUnlocked]: invisible over the
 * launching screen (or a home screen icon), it runs the waiting start
 * when a program of the distro turns out to run, or after the user
 * unlocks it; on a cancel the start is dropped. For a tile with a lock of
 * its own only the user can.
 */
class UnlockActivity : DialogHostActivity() {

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
        val asked = intent.getStringExtra(EXTRA_TILE)?.let {
            DistroLock.Tile(it, intent.getStringExtra(EXTRA_TILE_NAME).orEmpty(), intent.getBooleanExtra(EXTRA_DATABASES, false))
        }
        lifecycleScope.launch {
            val tile = asked?.takeIf { !DistroLock.allowsTile(applicationContext, inst.id, it.id) }
            if (tile == null && withContext(Dispatchers.IO) { DistroLock.hasPrograms(applicationContext, inst) }) {
                finishWith(true, inst.id)
                return@launch
            }
            val title = getString(R.string.lock_prompt_title, tile?.name ?: DistroRegistry.displayLabel(inst))
            DistroLock.authenticate(this@UnlockActivity, title, databasesOf = inst.id.takeIf { asked?.databases == true }) { ok ->
                if (ok) DistroLock.noteAnswer(inst.id)
                finishWith(ok, inst.id, tile)
            }
        }
    }

    private fun finishWith(ok: Boolean, id: String?, tile: DistroLock.Tile? = null) {
        if (done) return
        done = true
        val action = DistroLock.take(token)
        if (ok && id != null) {
            DistroLock.grant(id)
            if (tile != null) DistroLock.grantTile(id, tile.id)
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
        private const val EXTRA_TILE = "tile"
        private const val EXTRA_TILE_NAME = "tileName"
        private const val EXTRA_DATABASES = "databases"
        private const val EXTRA_TOKEN = "token"

        fun intent(context: Context, installId: String, tile: DistroLock.Tile?, token: Int): Intent =
            Intent(context, UnlockActivity::class.java)
                .putExtra(EXTRA_ID, installId)
                .putExtra(EXTRA_TILE, tile?.id)
                .putExtra(EXTRA_TILE_NAME, tile?.name)
                .putExtra(EXTRA_DATABASES, tile?.databases == true)
                .putExtra(EXTRA_TOKEN, token)
    }
}
