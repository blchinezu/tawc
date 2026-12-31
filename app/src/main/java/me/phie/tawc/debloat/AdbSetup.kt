package me.phie.tawc.debloat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tell
import me.phie.tawc.ui.tonalButton

/**
 * What to do, once, so that [DebloatLink] gets its connection: asked when it
 * said that something is missing. Make it in [activity]'s onCreate. [ready]:
 * try again; it is also called when the pairing worked but nothing connects,
 * as the next try says why.
 */
class AdbSetup(
    private val activity: AppCompatActivity,
    private val inst: () -> Installation,
    private val cancelled: () -> Unit,
    private val ready: () -> Unit,
) {
    private var dialog: AlertDialog? = null
    private var body: LinearLayout? = null
    private val mayNotify = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { startPairing() }

    init {
        activity.lifecycleScope.launch { Pairing.state.collect(::onPairing) }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            // Back from Android's page with nothing left to do there.
            override fun onStart(owner: LifecycleOwner) {
                if (isShowing) fill()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                if (activity.isFinishing) Pairing.stop()
                dialog?.dismiss()
            }
        })
    }

    val isShowing: Boolean get() = dialog?.isShowing == true

    fun show() {
        if (!isShowing) {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(12), dp(24), 0)
            }
            body = col
            dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.debloater_setup_title)
                .setView(ScrollView(activity).apply { addView(col) })
                .setNegativeButton(R.string.action_cancel) { _, _ ->
                    Pairing.stop()
                    cancelled()
                }
                .setCancelable(false)
                .show()
        }
        fill()
    }

    private fun fill() {
        val col = body ?: return
        col.removeAllViews()
        fun add(v: View, wide: Boolean = false, top: Int = 0, bottom: Int = 0) =
            col.addView(v, LinearLayout.LayoutParams(if (wide) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT).also { it.setMargins(0, activity.dp(top), 0, activity.dp(bottom)) })
        fun line(text: Int, faint: Boolean = false) = add(
            TextView(activity).apply {
                setText(text)
                textSize = if (faint) 13f else 15f
                if (faint) alpha = 0.7f
            },
            wide = true, top = if (faint) 12 else 0, bottom = 12,
        )
        val open = activity.getString(R.string.debloater_setup_open)
        val about = activity.getString(R.string.debloater_setup_open_about)
        when {
            WirelessDebugging.developerOptions(activity) == false -> {
                line(R.string.debloater_setup_developer)
                add(activity.primaryButton(about) { WirelessDebugging.openAbout(activity) }, wide = true)
            }
            // Paired, but Android didn't let TAWC have the switch.
            DebloatLink.isPaired(inst().id) -> {
                line(R.string.debloater_setup_switch)
                add(activity.primaryButton(open) { WirelessDebugging.open(activity) }, wide = true)
                add(activity.tonalButton(activity.getString(R.string.debloater_setup_go_on)) { end(); ready() }, top = 8)
            }
            else -> {
                line(R.string.debloater_setup_why)
                line(R.string.debloater_setup_steps)
                add(activity.primaryButton(open) { askNotify() }, wide = true)
                if (Pairing.state.value is Pairing.State.Ready) codeField(col)
                if (WirelessDebugging.developerOptions(activity) == null) {
                    line(R.string.debloater_setup_developer_maybe, faint = true)
                    add(activity.tonalButton(about) { WirelessDebugging.openAbout(activity) }, wide = true)
                }
                line(R.string.debloater_setup_keeps, faint = true)
            }
        }
    }

    private fun end() {
        Pairing.stop()
        dialog?.dismiss()
        dialog = null
        body = null
    }

    /** With TAWC beside Android's page the code can go in here as well. */
    private fun codeField(col: LinearLayout) {
        val field = EditText(activity).apply {
            hint = activity.getString(R.string.debloater_pair_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setOnEditorActionListener { v, _, _ -> Pairing.submit(activity, v.text.toString()); true }
        }
        col.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(activity.tonalButton(activity.getString(R.string.debloater_pair_type)) { Pairing.submit(activity, field.text.toString()) })
    }

    /** The code goes into a notification, so those must be allowed. */
    private fun askNotify() {
        val needed = Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needed) mayNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else startPairing()
    }

    private fun startPairing() {
        Pairing.start(activity, inst(), activity.taskId)
        if (!WirelessDebugging.open(activity)) activity.tell(null, activity.getString(R.string.debloater_no_settings))
    }

    private fun onPairing(state: Pairing.State) {
        when (state) {
            // Broken: going on says what is wrong.
            Pairing.State.Done, Pairing.State.Broken -> if (isShowing) {
                end()
                ready()
            }
            is Pairing.State.Ready -> if (isShowing) fill()
            else -> Unit
        }
    }
}
