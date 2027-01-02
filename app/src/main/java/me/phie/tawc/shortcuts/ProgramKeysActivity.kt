package me.phie.tawc.shortcuts

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import me.phie.tawc.R
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.location.PhoneLocation
import me.phie.tawc.ui.DialogHostActivity
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.note
import me.phie.tawc.ui.switchRow

/**
 * Asks for the keys of a program's shortcuts, whether it may type into
 * other windows, or whether it may know where the phone is ([Questions]);
 * or shows the first two for a change, from the program's page ([edit]).
 */
class ProgramKeysActivity : DialogHostActivity() {
    private var questionId = 0
    private var answered = false
    private var dialog: AlertDialog? = null
    private val fields = ArrayList<Pair<Shortcut, KeyComboField>>()
    private var program = ""
    /** Android asks now, or has been asked. */
    private var atAndroid = false
    private var couldExplain = false

    private val android = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val ok = PhoneLocation.permitted(this)
        if (!ok && !couldExplain && !canExplain()) PhoneLocation.sayNotPermitted(applicationContext)
        answer(ok)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        questionId = intent.getIntExtra(EXTRA_QUESTION, 0)
        if (questionId == 0) {
            val installId = intent.getStringExtra(EXTRA_INSTALL) ?: return finish()
            program = intent.getStringExtra(EXTRA_PROGRAM) ?: return finish()
            val keys = KeysStore.of(this, installId).load().of(program)
            val types = switchRow(getString(R.string.type_allowed), on = keys.types) {}
            return showKeys(installId, intent.getStringExtra(EXTRA_NAME) ?: program, keys.shortcuts, types) { new ->
                GlobalShortcuts.save(applicationContext, installId, program, new, types.checked)
            }
        }
        val question = Questions.shown(questionId)
        program = question?.program.orEmpty()
        when (val q = question) {
            is Questions.Keys -> showKeys(q.installId, q.name, q.shortcuts, null) { answer(Questions.Chosen.Saved(it)) }
            is Questions.Typing -> showTyping(q)
            is Questions.Location -> if (q.allowed) askAndroid() else showLocation(q)
            null -> finish()
        }
    }

    private fun showTyping(q: Questions.Typing) {
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.type_question_title, q.name))
            .setMessage(getString(R.string.type_question, q.name, distroName(q.installId)))
            .setPositiveButton(R.string.type_allow) { _, _ -> answer(true) }
            .setNegativeButton(R.string.type_deny) { _, _ -> answer(false) }
            .setOnDismissListener { finish() }
            .show()
    }

    private fun showLocation(q: Questions.Location) {
        fun keep(yes: Boolean) = KeysStore.of(applicationContext, q.installId).update(q.program) { it.copy(location = yes) }
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.location_question_title, q.name))
            .setMessage(getString(R.string.location_question, q.name, distroName(q.installId)))
            .setPositiveButton(R.string.type_allow) { _, _ ->
                keep(true)
                askAndroid()
            }
            .setNegativeButton(R.string.type_deny) { _, _ ->
                keep(false)
                answer(false)
            }
            .setOnDismissListener { if (!atAndroid) finish() }
            .show()
    }

    private fun askAndroid() {
        if (PhoneLocation.permitted(this)) {
            answer(true)
            return finish()
        }
        atAndroid = true
        couldExplain = canExplain()
        android.launch(PhoneLocation.PERMISSIONS)
    }

    private fun canExplain() = PhoneLocation.PERMISSIONS.any(::shouldShowRequestPermissionRationale)

    private fun showKeys(installId: String, name: String, shortcuts: List<Shortcut>, below: Row?, save: (List<Shortcut>) -> Unit) {
        val pad = dp(24)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        list.addView(note(getString(R.string.shortcut_intro, distroName(installId))))
        val others = KeysStore.of(this, installId).load()
        for (s in shortcuts) {
            val box = TextInputLayout(this).apply {
                hint = s.about
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                helperText = getString(R.string.shortcut_press)
                endIconMode = TextInputLayout.END_ICON_CUSTOM
                setEndIconDrawable(R.drawable.sym_delete)
                endIconContentDescription = getString(R.string.shortcut_remove)
            }
            val field = KeyComboField(box.context)
            field.combo = s.combo
            field.onCombo = { combo ->
                for ((_, f) in fields) if (f !== field && f.combo == combo) f.combo = null
                val other = others.find(combo)?.first?.name?.takeIf { it != program }
                box.helperText = if (other != null) getString(R.string.shortcut_taken, other) else getString(R.string.shortcut_press)
            }
            box.setEndIconOnClickListener { field.combo = null }
            box.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            list.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
            fields += s to field
        }
        below?.let { list.addView(group(it), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }) }
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.shortcut_title, name))
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton(R.string.editor_save) { _, _ -> save(fields.map { (s, f) -> s.copy(combo = f.combo) }) }
            .setNegativeButton(R.string.action_cancel, null)
            .setOnDismissListener { finish() }
            .create().apply {
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                show()
            }
        fields.firstOrNull()?.second?.requestFocus()
    }

    private fun distroName(installId: String): String = InstallationStore(this).load(installId)?.let(DistroRegistry::displayLabel) ?: installId

    private fun answer(with: Any) {
        answered = true
        Questions.answer(questionId, with)
    }

    override fun onDestroy() {
        super.onDestroy()
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        // Left without an answer.
        if (questionId != 0 && !answered && !isChangingConfigurations) {
            Questions.answer(questionId, if (Questions.shown(questionId) is Questions.Keys) Questions.Chosen.Cancelled else false)
        }
    }

    companion object {
        private const val EXTRA_QUESTION = "question"
        private const val EXTRA_INSTALL = "install"
        private const val EXTRA_PROGRAM = "program"
        private const val EXTRA_NAME = "name"

        internal fun question(context: Context, id: Int): Intent =
            Intent(context, ProgramKeysActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK).putExtra(EXTRA_QUESTION, id)

        /** For what [program] has already. */
        internal fun edit(context: Context, installId: String, program: String, name: String): Intent =
            Intent(context, ProgramKeysActivity::class.java)
                .putExtra(EXTRA_INSTALL, installId).putExtra(EXTRA_PROGRAM, program).putExtra(EXTRA_NAME, name)
    }
}
