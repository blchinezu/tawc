package me.phie.tawc.share

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.phie.tawc.R
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.launcher.IconLoader
import java.lang.ref.WeakReference
import com.google.android.material.R as MaterialR

/**
 * The picker of [ScreenShares]: the Android screen, or which open Linux
 * window an app gets to see. For the screen Android then asks for itself,
 * and offers a single app too. Leaving it any other way than by a pick
 * shares nothing.
 */
class ShareWindowActivity : AppCompatActivity() {
    private var requestId = 0
    /** Android's own dialog is up, or has handed the request on. */
    private var askingAndroid = false

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            // Now, while this is visible: that is what lets the service
            // keep the microphone and camera.
            runCatching { ShareScreenService.start(this, requestId, data) }.onFailure {
                Log.w("tawc", "share: no screen service", it)
                ScreenShares.choose(requestId, null)
            }
        } else {
            ScreenShares.choose(requestId, null)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getIntExtra(EXTRA_REQUEST, 0)
        val question = ScreenShares.question(requestId)
        if (question == null) {
            finish()
            return
        }
        showing = WeakReference(this)
        if (savedInstanceState?.getBoolean(STATE_ASKING) == true) {
            askingAndroid = true
            return
        }
        // Null: the Android screen.
        val choices = ArrayList<OpenWindow?>()
        if (question.screen) choices += null
        if (question.windows) choices += NativeBridge.openWindows().filter { it.title.isNotEmpty() || it.appId.isNotEmpty() }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.share_title, question.requester))
            .setAdapter(Choices(choices)) { _, i ->
                val window = choices[i]
                if (window == null) askAndroid() else ScreenShares.choose(requestId, window.activityId)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .setOnDismissListener { if (!askingAndroid) finish() }
            .show()
    }

    private fun askAndroid() {
        askingAndroid = true
        consent.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ASKING, askingAndroid)
    }

    override fun onDestroy() {
        super.onDestroy()
        // No-op after a pick; the screen's is the service's to make.
        if (!isChangingConfigurations && !askingAndroid) ScreenShares.choose(requestId, null)
    }

    private inner class Choices(choices: List<OpenWindow?>) : ArrayAdapter<OpenWindow?>(this, 0, choices) {
        private val icons = IconLoader(lifecycleScope, px(ICON_DP))

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? Row ?: Row()
            val window = getItem(position)
            if (window == null) {
                row.title.setText(R.string.share_screen)
                row.app.setText(R.string.share_screen_detail)
                row.app.visibility = View.VISIBLE
                icons.load("", row.icon, R.drawable.ic_share_screen)
                return row
            }
            val title = ScreenShares.label(window)
            row.title.text = title
            row.app.text = window.desktopName.ifEmpty { window.appId }
            row.app.visibility = if (row.app.text.isEmpty() || row.app.text == title) View.GONE else View.VISIBLE
            icons.load(window.iconPath, row.icon, R.drawable.ic_app_fallback)
            return row
        }
    }

    /** Icon, window title, and the app's name under it. */
    private inner class Row : LinearLayout(this) {
        val icon = ImageView(context)
        val title = text(MaterialR.style.TextAppearance_Material3_BodyLarge, lines = 2)
        val app = text(MaterialR.style.TextAppearance_Material3_BodySmall, lines = 1)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(56)
            setPadding(px(24), px(8), px(24), px(8))
            addView(icon, LayoutParams(px(ICON_DP), px(ICON_DP)))
            val texts = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(title)
                addView(app)
            }
            addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(16) })
        }

        private fun text(style: Int, lines: Int) = TextView(context).apply {
            setTextAppearance(style)
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun px(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_REQUEST = "request"
        private const val STATE_ASKING = "asking"
        private const val ICON_DP = 40
        private var showing = WeakReference<ShareWindowActivity>(null)

        fun intent(context: Context, requestId: Int): Intent =
            Intent(context, ShareWindowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                .putExtra(EXTRA_REQUEST, requestId)

        /** The app gave up on [requestId]: close its picker. Any thread. */
        fun dismiss(requestId: Int) {
            val activity = showing.get() ?: return
            activity.runOnUiThread { if (activity.requestId == requestId) activity.finish() }
        }
    }
}
