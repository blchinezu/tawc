package me.phie.tawc.zerotier

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.phie.tawc.R

/**
 * Gets TAWC what it needs to see Wi-Fi names ([ZtWifi.blocker]): Android's
 * question, the app's page once Android no longer asks, or the Location
 * switch. Goes by what is missing now, never by what was asked before.
 * Create it with the activity.
 */
internal class ZtLocationAsk(private val activity: ComponentActivity) {
    private var then: (() -> Unit)? = null
    private var couldExplain = false
    /** Android answered by itself, without a question. */
    private var silent = false
    private var inSettings = false

    private val question = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        silent = blocker() == ZtWifiUnknown.NO_PERMISSION && !couldExplain && !canExplain()
        finish()
    }

    init {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (!inSettings) return
                inSettings = false
                finish()
            }
        })
    }

    private fun blocker() = ZtWifi.blocker(activity)

    private fun canExplain() = activity.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)

    /** Android's question if the permission is missing; [then] runs after, whatever the answer. */
    fun ask(then: () -> Unit) {
        this.then = then
        if (blocker() != ZtWifiUnknown.NO_PERMISSION) return finish()
        couldExplain = canExplain()
        question.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    /** Whatever is missing, also when Android doesn't ask; [then] runs after, whatever the outcome. */
    fun fix(then: () -> Unit) {
        when (blocker()) {
            ZtWifiUnknown.NO_PERMISSION ->
                if (silent) appPage(then)
                else ask { if (silent && blocker() == ZtWifiUnknown.NO_PERMISSION) appPage(then) else then() }
            ZtWifiUnknown.LOCATION_OFF -> settings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), then)
            else -> then()
        }
    }

    private fun appPage(then: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.zt_wifi_allow)
            .setMessage(R.string.zt_wifi_app_page)
            .setNegativeButton(R.string.action_cancel) { _, _ -> then() }
            .setPositiveButton(R.string.zt_wifi_app_page_open) { _, _ ->
                settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)), then)
            }
            .setOnCancelListener { then() }
            .show()
    }

    private fun settings(intent: Intent, then: () -> Unit) {
        this.then = then
        inSettings = runCatching { activity.startActivity(intent) }.isSuccess
        if (!inSettings) finish()
    }

    private fun finish() {
        ZeroTier.checkWifi()
        val f = then
        then = null
        f?.invoke()
    }
}
