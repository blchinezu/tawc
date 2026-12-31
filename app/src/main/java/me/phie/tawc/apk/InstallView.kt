package me.phie.tawc.apk

import android.content.Context
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.progressBar
import me.phie.tawc.ui.show
import me.phie.tawc.ui.switchRow
import me.phie.tawc.update.Release

/** What [InstallApkActivity] shows of an [InstallJob], as views. */
internal class InstallView(private val context: Context, private val actions: Actions) {
    interface Actions {
        fun install()
        fun installByAndroid()
        fun getAdb()
        fun uninstallOld()
        fun openApp()

        /** Stops an install at work. */
        fun cancel()
        fun close()
    }

    /** What the job is about, whatever its state. */
    class About(val title: String, val info: ApkInfo?, val update: Release?, val size: Long, val isTawc: Boolean, val opens: Boolean)

    private var bar: com.google.android.material.progressindicator.LinearProgressIndicator? = null
    private var step: TextView? = null

    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val root: View get() = column

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun add(v: View, top: Int) =
        column.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(top) })

    private fun text(s: CharSequence, top: Int = 12, color: Int = context.look.ink) = add(context.note(s, color, 15f).apply { setPadding(dp(4), 0, dp(4), 0) }, top)

    private fun faint(s: CharSequence, top: Int = 8) = add(context.note(s, sp = 13.5f).apply { setPadding(dp(4), 0, dp(4), 0) }, top)

    private fun main(label: Int, vararg args: Any, onClick: () -> Unit) = add(context.button(str(label, *args), ButtonKind.MAIN, onClick = onClick), 18)

    private fun other(label: Int, kind: ButtonKind = ButtonKind.PLAIN, onClick: () -> Unit) = add(context.button(str(label), kind, onClick = onClick), 8)

    fun show(about: About, state: InstallJob.State) {
        val known = step
        // Only the numbers change: a bar made anew would jump.
        if (state is InstallJob.State.Working && known != null && known.tag == state.stoppable) {
            known.text = state.text
            bar?.show(state.percent)
            return
        }
        bar = null
        step = null
        column.removeAllViews()
        add(head(about), 10)
        when (state) {
            InstallJob.State.Reading -> working(str(R.string.apk_reading), -1, stoppable = true)
            is InstallJob.State.Working -> working(state.text, state.percent, state.stoppable)
            is InstallJob.State.Ask -> ask(about, state)
            is InstallJob.State.Failed -> {
                text(state.text, color = context.look.bad)
                if (state.detail.isNotBlank() && state.detail != state.text) faint(state.detail)
                if (state.android) {
                    faint(str(R.string.apk_android_can), 12)
                    main(R.string.apk_try_again) { actions.install() }
                    other(R.string.apk_use_android) { actions.installByAndroid() }
                } else {
                    main(R.string.apk_close) { actions.close() }
                }
            }
            is InstallJob.State.Installed -> {
                text(str(R.string.apk_installed, about.title))
                state.note?.let { faint(it) }
                if (about.opens) {
                    main(R.string.apk_open) { actions.openApp() }
                    other(R.string.apk_done) { actions.close() }
                } else {
                    main(R.string.apk_done) { actions.close() }
                }
            }
            is InstallJob.State.Setup, InstallJob.State.Closed -> Unit
        }
    }

    private fun working(text: String, percent: Int, stoppable: Boolean) {
        step = context.note(text, context.look.ink, 15f).apply {
            setPadding(dp(4), 0, dp(4), 0)
            tag = stoppable
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also { add(it, 16) }
        bar = context.progressBar().also {
            add(it, 12)
            it.show(percent)
        }
        if (stoppable) other(R.string.action_cancel, ButtonKind.TEXT) { actions.cancel() }
    }

    private fun ask(about: About, s: InstallJob.State.Ask) {
        val info = about.info
        about.update?.takeIf { it.changes.isNotEmpty() }?.let { add(changes(it), 14) }
        val old = info?.old
        if (info != null && old != null && info.blocked) {
            val why = if (old.sameSigner == false) R.string.apk_other_signer else R.string.apk_older
            add(context.card(context.note(str(why, about.title, old.version), context.look.warn), radius = 18f, pad = 14), 14)
            if (old.system || about.isTawc) faint(str(if (about.isTawc) R.string.apk_blocked_tawc else R.string.apk_blocked_system), 10)
            else main(R.string.apk_uninstall_old) { actions.uninstallOld() }
            other(R.string.action_cancel, ButtonKind.TEXT) { actions.close() }
            return
        }
        if (s.running.isNotEmpty()) {
            val list = s.running.joinToString("\n") { (distro, names) -> "$distro: ${names.joinToString(", ")}" }
            // After Android's installer nothing is left that could open it.
            val closes = str(R.string.apk_closes) + if (s.way == InstallJob.Way.ADB) " " + str(R.string.apk_opens_again) else ""
            add(context.card(context.note(closes, context.look.warn), context.note(list), radius = 18f, pad = 14), 14)
        }
        if (s.metered) text(str(R.string.apk_metered, Formatter.formatShortFileSize(context, about.size)), color = context.look.warn)
        val yes = if (info?.old != null || about.update != null) R.string.apk_update else R.string.apk_install
        when (s.way) {
            InstallJob.Way.ADB -> {
                add(
                    context.group(
                        context.switchRow(str(R.string.apk_skip_check), str(R.string.apk_skip_check_detail), on = Settings.skipInstallCheck) { Settings.skipInstallCheck = it },
                    ),
                    14,
                )
                main(yes) { actions.install() }
            }
            InstallJob.Way.NO_WIFI -> {
                text(str(R.string.apk_no_wifi))
                main(R.string.apk_use_android) { actions.installByAndroid() }
            }
            InstallJob.Way.NO_ADB -> {
                text(str(R.string.apk_no_adb))
                main(R.string.apk_get_adb) { actions.getAdb() }
                other(R.string.apk_use_android) { actions.installByAndroid() }
            }
        }
        other(R.string.action_cancel, ButtonKind.TEXT) { actions.close() }
    }

    private fun changes(release: Release): View = context.note(
        release.changes.take(MOST).joinToString("\n") { "- $it" } + if (release.changes.size > MOST) "\n" + str(R.string.update_more, release.changes.size - MOST) else "",
        context.look.ink, 14.5f,
    ).apply { setPadding(dp(4), 0, dp(4), 0) }

    private fun head(about: About): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(4), 0)
        val icon = about.info?.icon ?: if (about.isTawc) context.applicationInfo.loadIcon(context.packageManager) else context.getDrawable(R.drawable.sym_android)?.mutate()?.apply { setTint(look.muted) }
        addView(ImageView(context).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(dp(52), dp(52)).also { it.marginEnd = dp(14) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply {
                text = about.title
                look(18f, look.ink, 650)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val line = line(about)
            if (line.isNotEmpty()) addView(context.note(line, sp = 13.5f))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    /** "1.2, installed is 1.1", its size. */
    private fun line(about: About): String {
        val info = about.info
        val size = if (about.size > 0) Formatter.formatShortFileSize(context, about.size) else null
        val version = when {
            info?.old != null && info.old.code == info.code && info.old.version == info.version -> str(R.string.apk_same_version, info.version)
            about.update != null -> me.phie.tawc.BuildConfig.VERSION_NAME.let { str(R.string.apk_versions, about.update.version, Release.number(it) ?: it) }
            info?.old != null -> str(R.string.apk_versions, info.version, info.old.version)
            info != null -> str(R.string.apk_version, info.version)
            else -> null
        }
        return listOfNotNull(version, size).joinToString(" · ")
    }

    private companion object {
        /** Changes shown before "and more". */
        const val MOST = 12
    }
}
