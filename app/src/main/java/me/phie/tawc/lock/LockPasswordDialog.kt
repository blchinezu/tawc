package me.phie.tawc.lock

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.sync.SyncEngine

/** Asks for the [LockPassword], or for a new one. Works over any activity, also one without a Material theme. Main thread. */
internal object LockPasswordDialog {
    private val tries = LockTries()

    /** [done] runs once; false for a cancel. */
    fun ask(activity: Activity, title: CharSequence, done: (Boolean) -> Unit) {
        val password = LockPassword(activity)
        val form = Form(activity)
        // It has one by now, which may not be the user's: this once the password still counts.
        if (DistroLock.hasScreenLock(activity)) form.text(R.string.lock_password_once)
        val field = form.field(R.string.lock_password_hint)
        form.show(title, R.string.lock_unlock, field, done) { finish ->
            val wait = tries.wait(SystemClock.elapsedRealtime())
            if (wait > 0) {
                field.fail(activity.getString(R.string.lock_password_wait, (wait + 999) / 1000))
                return@show
            }
            work({ password.matches(field.value) }) { right ->
                tries.tried(right == true, SystemClock.elapsedRealtime())
                if (right == true) {
                    password.setUsedHere(!DistroLock.hasScreenLock(activity))
                    finish(true)
                } else {
                    field.clear()
                    field.fail(activity.getString(R.string.lock_password_wrong))
                }
            }
        }
    }

    /** Has the user choose one, in place of any there is; [done] as in [ask]. */
    fun choose(activity: Activity, done: (Boolean) -> Unit) {
        val form = Form(activity)
        form.text(R.string.lock_password_detail)
        val field = form.field(R.string.lock_password_hint)
        val again = form.field(R.string.lock_password_repeat)
        form.show(activity.getString(R.string.lock_password_title), R.string.action_save, again, done) { finish ->
            val text = field.value
            if (text.length < LockPassword.MIN_LENGTH) {
                field.fail(activity.getString(R.string.lock_password_short, LockPassword.MIN_LENGTH))
            } else if (text != again.value) {
                again.fail(activity.getString(R.string.lock_password_differs))
            } else {
                work({ LockPassword(activity).set(text, usedHere = !DistroLock.hasScreenLock(activity)) }) { saved ->
                    if (saved == null) return@work again.fail(activity.getString(R.string.lock_password_failed))
                    SyncEngine.kick(0)
                    finish(true)
                }
            }
        }
    }

    private class Field(val layout: TextInputLayout, val edit: TextInputEditText) {
        val value: String get() = edit.text.toString()

        fun fail(why: String) {
            layout.error = why
            edit.requestFocus()
        }

        fun clear() = edit.setText("")
    }

    private class Form(private val activity: Activity) {
        private val context: Context = ContextThemeWrapper(activity, R.style.Theme_Tawc)
        private val pad = (20 * activity.resources.displayMetrics.density).toInt()
        private val fields = ArrayList<Field>()
        private val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        private lateinit var dialog: AlertDialog
        private var working = false

        fun text(what: Int) = content.addView(TextView(context).apply {
            setText(what)
            textSize = 15f
            setPadding(0, 0, 0, pad / 2)
        })

        fun field(hint: Int): Field {
            val layout = TextInputLayout(context).apply {
                this.hint = context.getString(hint)
                endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            val edit = TextInputEditText(layout.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
            }
            layout.addView(edit)
            content.addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return Field(layout, edit).also(fields::add)
        }

        /** Its result, or null when it failed, goes to [then], unless the dialog is gone by then. */
        fun <T : Any> work(what: () -> T, then: (T?) -> Unit) {
            working = true
            buttons()
            CoroutineScope(Dispatchers.Main).launch {
                val result = withContext(Dispatchers.Default) {
                    runCatching(what).onFailure { Log.w("tawc", "lock password: ${it.javaClass.simpleName}") }.getOrNull()
                }
                working = false
                if (!dialog.isShowing) return@launch
                buttons()
                then(result)
            }
        }

        private fun buttons() {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = !working
        }

        /** [submit] is the button and Enter in [last]. */
        fun show(title: CharSequence, button: Int, last: Field, done: (Boolean) -> Unit, submit: Form.(finish: (Boolean) -> Unit) -> Unit) {
            var over = false
            lateinit var watch: Application.ActivityLifecycleCallbacks
            fun finish(ok: Boolean) {
                if (over) return
                over = true
                activity.unregisterActivityLifecycleCallbacks(watch)
                if (dialog.isShowing) dialog.dismiss()
                done(ok)
            }
            dialog = MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setView(content)
                .setPositiveButton(button, null)
                .setNegativeButton(R.string.action_cancel) { _, _ -> finish(false) }
                .setOnCancelListener { finish(false) }
                .create()
            dialog.setCanceledOnTouchOutside(false)
            watch = object : Closing() {
                override fun onActivityDestroyed(activity: Activity) = finish(false)
            }
            activity.registerActivityLifecycleCallbacks(watch)
            @Suppress("DEPRECATION")
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.show()
            fun go() {
                if (over || working) return
                fields.forEach { it.layout.error = null }
                submit(::finish)
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { go() }
            last.edit.imeOptions = EditorInfo.IME_ACTION_DONE
            last.edit.setOnEditorActionListener { _, _, _ ->
                go()
                true
            }
            fields.first().edit.requestFocus()
        }
    }

    private abstract class Closing : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
}
