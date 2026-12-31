package me.phie.tawc.install

import android.os.Bundle
import android.widget.LinearLayout
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.label
import me.phie.tawc.ui.note

/**
 * Read-only reference page describing the install methods this APK
 * ships ([EnabledMethods]). Linked from "Add a distro" when more
 * than one method is enabled — the single-method case skips the link
 * since there's nothing to compare. Content lives here (in code, not
 * `notes/installation.md`) so it ships in the APK and is reachable
 * offline.
 */
class InstallMethodInfoActivity : TawcActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scaffold = buildChildScreen(getString(R.string.title_install_methods))
        val content = scaffold.content

        if (EnabledMethods.tawcroot) {
            section(
                content,
                getString(R.string.install_method_info_tawcroot_title),
                getString(R.string.install_method_info_tawcroot_body),
            )
        }
        if (EnabledMethods.proot) {
            section(
                content,
                getString(R.string.install_method_info_proot_title),
                getString(R.string.install_method_info_proot_body),
            )
        }
        if (EnabledMethods.chroot) {
            section(
                content,
                getString(R.string.install_method_info_chroot_title),
                getString(R.string.install_method_info_chroot_body),
            )
        }

        setContentView(scaffold.root)
    }

    private fun section(parent: LinearLayout, title: String, body: String) {
        parent.addView(label(title))
        parent.addView(note(body).apply { setPadding(dp(6), 0, dp(6), 0) })
    }
}
