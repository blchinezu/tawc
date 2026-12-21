package me.phie.tawc.lock

import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import java.util.concurrent.Executor

/**
 * The Settings distro card's lock row ([Installation.locked]). Locking
 * needs a screen lock on the phone and keeps the distro open until TAWC
 * leaves the foreground; unlocking for good asks first. Writes go
 * through [store] on [executor] (single-threaded, so taps commit in
 * order), gated to READY/FAILED like the card's other rows.
 */
internal fun buildLockCommitRow(
    activity: AppCompatActivity,
    store: InstallationStore,
    installation: Installation,
    executor: Executor,
): LinearLayout {
    val available = DistroLock.available(activity)
    val container = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    var reverting = false
    lateinit var checkbox: CheckBox

    fun revert(checked: Boolean) {
        reverting = true
        checkbox.isChecked = !checked
        reverting = false
    }

    fun commit(checked: Boolean) {
        executor.execute {
            val saved = store.update(installation.id) { current ->
                if (current.state == Installation.State.READY || current.state == Installation.State.FAILED) {
                    current.copy(locked = checked)
                } else {
                    null
                }
            }
            activity.runOnUiThread {
                if (saved == null) {
                    Toast.makeText(activity, activity.getString(R.string.lock_toggle_failed), Toast.LENGTH_SHORT).show()
                    revert(checked)
                } else if (checked) {
                    // Whoever just locked it is still in it.
                    DistroLock.grant(installation.id)
                }
            }
        }
    }

    checkbox = CheckBox(activity).apply {
        text = activity.getString(R.string.lock_toggle_label)
        isChecked = installation.locked
        isEnabled = available || installation.locked
        setOnCheckedChangeListener { _, checked ->
            if (reverting) return@setOnCheckedChangeListener
            if (checked || !DistroLock.available(activity)) {
                commit(checked)
                return@setOnCheckedChangeListener
            }
            val title = activity.getString(R.string.lock_prompt_title, DistroRegistry.displayLabel(installation))
            DistroLock.authenticate(activity, title) { ok -> if (ok) commit(false) else revert(false) }
        }
    }
    container.addView(checkbox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    container.addView(
        TextView(activity).apply {
            text = activity.getString(if (available) R.string.lock_toggle_description else R.string.lock_toggle_no_screen_lock)
            textSize = 12f
            alpha = 0.7f
        },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )
    return container
}
