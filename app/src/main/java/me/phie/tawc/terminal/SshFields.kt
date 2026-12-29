package me.phie.tawc.terminal

import android.content.Context
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import me.phie.tawc.R
import me.phie.tawc.ui.verticalLp

/**
 * An SSH tile in the tile editor:
 * ```
 * SSH command   [ ssh me@box          ]
 * Password      [ ........            ]
 * [ ] Through an entry machine
 *       SSH command, Password
 * [ ] Connect differently on a VPN
 *       SSH command, Password, [x] Through an entry machine ...
 * Then run      [ screen -dr          ]
 * ```
 * A box that is ticked fills what it shows: on a VPN with the machine above,
 * an entry machine with the last one.
 */
internal class SshFields(
    private val context: Context,
    tile: SshTile?,
    private val saved: SshSecrets,
    /** The entry machine last used in this distro. */
    private val lastEntry: SshLogin?,
    /** Runs what it is given when [lastEntry] may be used, if at all: its tile can have a lock. */
    private val whenUnlocked: (() -> Unit) -> Unit,
    private val changed: () -> Unit,
) {
    val view = column()
    private val pad = (16 * context.resources.displayMetrics.density).toInt()

    private val direct = Route(view, tile?.direct, isVpn = false)
    private val onVpn: CheckBox
    private val vpn: Route
    private val run: EditText

    init {
        val block = column().apply { setPadding(pad, 0, 0, 0) }
        vpn = Route(block, tile?.vpn, isVpn = true)
        onVpn = check(view, R.string.ssh_on_vpn, R.string.ssh_on_vpn_detail, tile?.vpn != null) { on ->
            if (on) vpn.startFrom(direct)
            block.isVisible = on
        }
        block.isVisible = onVpn.isChecked
        view.addView(block, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        run = command(view, R.string.ssh_run, tile?.run, R.string.ssh_run_hint)
        detail(view, R.string.ssh_run_detail)
    }

    /** As typed; may not be [SshTile.isComplete]. */
    val tile: SshTile
        get() = SshTile(direct.route, vpn.route.takeIf { onVpn.isChecked }, run.text.toString().trim().ifEmpty { null })

    val secrets: SshSecrets
        get() = direct.addTo(SshSecrets()).let { if (onVpn.isChecked) vpn.addTo(it) else it }

    /** One way to the machine; [isVpn]: the one for a VPN. */
    private inner class Route(parent: LinearLayout, route: SshRoute?, private val isVpn: Boolean) {
        private val machine = Login(
            parent, R.string.ssh_command, R.string.ssh_command_hint, route?.command,
            route?.let { saved.get(isVpn, SshSlot.MACHINE, it) },
        )
        private val block = column().apply { setPadding(pad, 0, 0, 0) }
        // On a VPN the entry machine is what it is for.
        private val through = check(
            parent, R.string.ssh_through, R.string.ssh_through_detail, if (route == null) isVpn else route.entry != null,
        ) {
            if (it) fillEntry()
            block.isVisible = it
        }
        private val entry = Login(
            block, R.string.ssh_entry_command, R.string.ssh_entry_hint, route?.entry,
            route?.takeIf { it.entry != null }?.let { saved.get(isVpn, SshSlot.ENTRY, it) },
        )

        init {
            if (!isVpn) detail(parent, R.string.ssh_password_detail, before = through)
            block.isVisible = through.isChecked
            parent.addView(block, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val route: SshRoute
            get() = SshRoute(machine.value.command.trim(), entry.value.command.trim().takeIf { through.isChecked })

        fun addTo(secrets: SshSecrets): SshSecrets {
            val route = route
            val machine = secrets.with(isVpn, SshSlot.MACHINE, route, machine.value.password)
            return if (route.entry == null) machine else machine.with(isVpn, SshSlot.ENTRY, route, entry.value.password)
        }

        /** The machine is usually the same one. */
        fun startFrom(other: Route) {
            machine.fillFrom(other.machine.value)
            if (through.isChecked) fillEntry()
        }

        /** With the one typed for the other way, else the last one. */
        private fun fillEntry() {
            val other = if (isVpn) direct else vpn.takeIf { onVpn.isChecked }
            val typed = other?.takeIf { it.through.isChecked }?.entry?.value?.takeIf { it.command.isNotBlank() }
            if (typed != null) entry.fillFrom(typed)
            else if (lastEntry != null && entry.wants(lastEntry)) whenUnlocked { entry.fillFrom(lastEntry) }
        }
    }

    /** The command and password of one machine. */
    private inner class Login(parent: LinearLayout, title: Int, hint: Int, command: String?, password: String?) {
        private val command = command(parent, title, command, hint)
        private val password = Password(parent, password)

        val value: SshLogin get() = SshLogin(command.text.toString(), password.text, password.saved)

        /** [other] has something that is missing here. */
        fun wants(other: SshLogin): Boolean = value.or(other) != value

        fun fillFrom(other: SshLogin) {
            val old = value
            val new = old.or(other)
            if (new.command != old.command) command.setText(new.command)
            if (new.password != old.password) password.set(new)
        }
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private fun label(parent: LinearLayout, res: Int) =
        parent.addView(TextView(context).apply { setText(res); textSize = 14f }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

    private fun detail(parent: LinearLayout, res: Int, before: View? = null) {
        val text = TextView(context).apply {
            setText(res)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val at = before?.let(parent::indexOfChild) ?: -1
        parent.addView(text, at, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
    }

    private fun command(parent: LinearLayout, title: Int, value: String?, hintRes: Int): EditText {
        label(parent, title)
        val edit = EditText(context).apply {
            setText(value.orEmpty())
            setHint(hintRes)
            isSingleLine = true
            // Commands aren't words.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            doAfterTextChanged { changed() }
        }
        parent.addView(edit, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        return edit
    }

    /** One that is saved can be replaced and removed, but not looked at. */
    private inner class Password(parent: LinearLayout, value: String?) {
        private val layout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
            isHintEnabled = false
            // Not for the password manager: ssh asks for it, not a website.
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        private val edit = TextInputEditText(context).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            minHeight = (48 * resources.displayMetrics.density).toInt()
        }
        var saved = !value.isNullOrEmpty()
            private set(value) {
                field = value
                layout.endIconMode = if (value) TextInputLayout.END_ICON_CLEAR_TEXT else TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }

        val text: String get() = edit.text.toString()

        init {
            label(parent, R.string.ssh_password)
            layout.addView(edit)
            saved = saved
            edit.setText(value.orEmpty())
            edit.doAfterTextChanged {
                if (it.isNullOrEmpty() && saved) saved = false
                changed()
            }
            parent.addView(layout, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        }

        fun set(login: SshLogin) {
            // Also where the empty field was just made readable.
            if (login.saved) edit.transformationMethod = PasswordTransformationMethod.getInstance()
            edit.setText(login.password)
            saved = login.saved
        }
    }

    private fun check(parent: LinearLayout, title: Int, detail: Int, on: Boolean, change: (Boolean) -> Unit): CheckBox {
        val box = CheckBox(context).apply {
            setText(title)
            isChecked = on
            setOnCheckedChangeListener { _, checked ->
                change(checked)
                changed()
            }
        }
        parent.addView(box, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        detail(parent, detail)
        return box
    }
}
