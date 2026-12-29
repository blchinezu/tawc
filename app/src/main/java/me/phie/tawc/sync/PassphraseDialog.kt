package me.phie.tawc.sync

import android.content.DialogInterface
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import me.phie.tawc.R

/** Asks for the passphrase that everything in the sync folder is encrypted with ([ShareBox]). */
object PassphraseDialog {
    /** [next]: what is to be synced with it. [done] runs once, also when the user doesn't want to now. */
    fun show(activity: AppCompatActivity, typed: String = "", next: SyncConfig? = null, done: () -> Unit = {}) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val layout = TextInputLayout(activity).apply {
            hint = activity.getString(R.string.sync_passphrase_hint)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val field = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            setText(typed)
        }
        layout.addView(field)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sync_passphrase_title)
            .setView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
                addView(TextView(activity).apply {
                    setText(R.string.sync_passphrase_detail)
                    textSize = 15f
                    setPadding(0, 0, 0, pad / 2)
                })
                addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            })
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.sync_passphrase_later) { _, _ -> done() }
            .setOnCancelListener { done() }
            .show()
        dialog.setCanceledOnTouchOutside(false)
        val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        save.setOnClickListener {
            val text = field.text.toString()
            if (text.length < Passphrase.MIN_LENGTH) {
                layout.error = activity.getString(R.string.sync_passphrase_short, Passphrase.MIN_LENGTH)
                return@setOnClickListener
            }
            save.isEnabled = false
            SyncEngine.setPassphrase(text, replace = false, next) { answer ->
                if (activity.isDestroyed) return@setPassphrase
                dialog.dismiss()
                when (answer) {
                    SyncEngine.Typed.OK -> done()
                    SyncEngine.Typed.OTHER -> other(activity, text, next, done)
                    SyncEngine.Typed.FAILED -> failed(activity, done)
                }
            }
        }
    }

    private fun other(activity: AppCompatActivity, text: String, next: SyncConfig?, done: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sync_passphrase_other_title)
            .setMessage(R.string.sync_passphrase_other)
            .setPositiveButton(R.string.sync_passphrase_try_again) { _, _ -> show(activity, text, next, done) }
            .setNegativeButton(R.string.sync_passphrase_replace) { _, _ ->
                SyncEngine.setPassphrase(text, replace = true, next) { answer ->
                    if (activity.isDestroyed) return@setPassphrase
                    if (answer == SyncEngine.Typed.OK) done() else failed(activity, done)
                }
            }
            .setOnCancelListener { done() }
            .show()
    }

    private fun failed(activity: AppCompatActivity, done: () -> Unit) {
        Toast.makeText(activity, R.string.sync_passphrase_failed, Toast.LENGTH_LONG).show()
        done()
    }
}
