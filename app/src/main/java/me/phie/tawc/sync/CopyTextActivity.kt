package me.phie.tawc.sync

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import me.phie.tawc.R

/** Copies a text for a notification's button and goes: only a window in front may do that on every Android. */
class CopyTextActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing) return
        intent.getStringExtra(EXTRA_TEXT)?.let {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("TAWC", it))
            Toast.makeText(this, R.string.zt_copied, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    companion object {
        private const val EXTRA_TEXT = "text"

        fun intent(context: Context, text: String): Intent = Intent(context, CopyTextActivity::class.java)
            .putExtra(EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
