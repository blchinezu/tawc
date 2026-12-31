package me.phie.tawc.pages

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Build
import android.os.PersistableBundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.remote.KeyHost
import me.phie.tawc.remote.LocalNetwork
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.remote.RemoteState
import me.phie.tawc.remote.RemoteStatus
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.button
import me.phie.tawc.ui.card
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.input
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pickOnly
import me.phie.tawc.ui.radioRow
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import me.phie.tawc.zerotier.ZeroTier
import me.phie.tawc.zerotier.ZtGate
import java.io.IOException

/** Logging in to a distro from elsewhere: how, and while it is on, with which command. The state is [RemoteSession]'s (notes/remote-access.md). */
class RemotePage(host: PageHost, route: Route) : Page(host, route) {
    private val distro = route.a
    private lateinit var scroll: PageColumn
    private val body by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }
    private var starting = false
    private var shown: RemoteState? = null

    override fun create(): View {
        scroll = column()
        scroll.add(topBar(str(R.string.distro_remote), label(distro)))
        scroll.add(body)
        follow(RemoteSession.state) { render(it) }
        return scroll
    }

    private fun label(id: String): String = InstallationStore(context).load(id)?.let { DistroRegistry.displayLabel(it) } ?: id

    private fun add(v: View, top: Int = 0) = body.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = context.dp(top) })

    private fun render(state: RemoteState) {
        if (state == shown) return
        shown = state
        body.removeAllViews()
        when {
            state.running && state.distroId != distro -> {
                add(context.subtitle(str(R.string.remote_running_other, label(state.distroId ?: return))))
                add(context.button(str(R.string.remote_stop), ButtonKind.DANGER) { RemoteSession.stop() }, 10)
            }
            state.running -> running(state.status)
            else -> idle(state)
        }
    }

    /** What is chosen is kept as it is typed. */
    private fun idle(state: RemoteState) {
        add(context.subtitle(str(R.string.remote_sub)))
        val relay = field(Settings.remoteRelay, str(R.string.remote_relay_hint), url = true) { Settings.remoteRelay = it }
        add(context.label(str(R.string.remote_how)))
        add(choice(
            listOf(
                Triple(Settings.REMOTE_MODE_LOCAL, str(R.string.remote_mode_local), str(R.string.remote_mode_local_detail)),
                Triple(Settings.REMOTE_MODE_RELAY, str(R.string.remote_mode_relay), str(R.string.remote_mode_relay_detail)),
            ),
            Settings.remoteMode,
        ) { mode ->
            Settings.remoteMode = mode
            relay.visibility = if (mode == Settings.REMOTE_MODE_RELAY) View.VISIBLE else View.GONE
        })
        add(relay, 8)
        relay.visibility = if (Settings.remoteMode == Settings.REMOTE_MODE_RELAY) View.VISIBLE else View.GONE

        add(context.label(str(R.string.remote_login)))
        val user = field(Settings.remoteKeyUser, "", url = true) { Settings.remoteKeyUser = it.trim() }
        val paste = field(Settings.remotePastedKey, str(R.string.remote_key_paste_hint), lines = true) { Settings.remotePastedKey = it }
        fun showLogin(login: String) {
            val at = KeyHost.fromKey(login)
            user.visibility = if (at != null) View.VISIBLE else View.GONE
            user.hint = at?.let { str(R.string.remote_key_user_hint, it.label) }
            paste.visibility = if (login == Settings.REMOTE_LOGIN_PASTE) View.VISIBLE else View.GONE
        }
        val logins = listOf(Triple(Settings.REMOTE_LOGIN_SECRET, str(R.string.remote_login_secret), str(R.string.remote_login_secret_detail))) +
            KeyHost.entries.map { Triple(it.key, str(R.string.remote_login_keys, it.label), null) } +
            Triple(Settings.REMOTE_LOGIN_PASTE, str(R.string.remote_login_paste), null)
        add(choice(logins, Settings.remoteLogin) {
            Settings.remoteLogin = it
            showLogin(it)
        })
        add(user, 8)
        add(paste, 8)
        showLogin(Settings.remoteLogin)

        add(context.label(""))
        add(context.group(context.switchRow(str(R.string.remote_idle_close), on = Settings.remoteIdleClose) { Settings.remoteIdleClose = it }))

        // Only failures; a Stop or idle close needs no explanation.
        val last = state.status
        if (state.distroId == distro && last.state == "failed" && last.error.isNotEmpty()) add(context.note(last.error, context.look.bad).apply { setPadding(dp(6), 0, dp(6), 0) }, 12)
        add(context.button(str(if (starting) R.string.remote_starting else R.string.remote_start), ButtonKind.MAIN) { start() }.apply { isEnabled = !starting }, 18)
    }

    private fun choice(options: List<Triple<String, String, String?>>, now: String, pick: (String) -> Unit): View {
        val rows = ArrayList<Row>()
        for ((key, name, detail) in options) {
            lateinit var row: Row
            row = context.radioRow(name, detail, key == now) {
                rows.pickOnly(row)
                pick(key)
            }
            rows += row
        }
        return context.group(*rows.toTypedArray())
    }

    private fun field(value: String, hint: String, url: Boolean = false, lines: Boolean = false, change: (String) -> Unit): EditText = context.input(
        value, hint,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or (if (url) InputType.TYPE_TEXT_VARIATION_URI else 0) or
            (if (lines) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0),
    ).apply {
        if (lines) {
            minLines = 2
            maxLines = 5
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
        doAfterTextChanged { change(it.toString()) }
    }

    private fun running(s: RemoteStatus) {
        val ready = s.state == "ready"
        add(context.card(TextView(context).apply {
            setText(if (ready) R.string.remote_ready else if (s.state == "reconnecting") R.string.remote_status_reconnecting else R.string.remote_status_connecting)
            look(17f, if (ready) look.ok else look.ink, 600)
        }).apply {
            if (ready) addView(context.note(context.resources.getQuantityString(R.plurals.remote_connections, s.clients, s.clients)))
        }, 8)
        if (s.command.isNotEmpty()) {
            add(context.label(str(R.string.remote_command)))
            add(command(s.command))
            if (s.keySource.isNotEmpty()) add(context.note(str(R.string.remote_keys_from, s.keySource)).apply { setPadding(dp(6), 0, dp(6), 0) }, 8)
            add(context.label(str(R.string.remote_fingerprint)))
            // On one line that scrolls: a wrapped one would break anywhere.
            add(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(context.note(s.fingerprint).apply {
                    typeface = Typeface.MONOSPACE
                    textSize = 12f
                    setPadding(dp(6), 0, dp(6), 0)
                    setHorizontallyScrolling(true)
                    setTextIsSelectable(true)
                })
            })
        }
        if (s.secretDisabled) add(context.note(str(R.string.remote_secret_disabled), context.look.bad), 10)
        if (s.notice.isNotEmpty()) add(context.note(s.notice), 10)
        add(context.button(str(R.string.remote_stop), ButtonKind.DANGER) { RemoteSession.stop() }, 18)
    }

    /** What to type elsewhere. Where it doesn't fit, the destination goes to a second line. A tap copies it as one line. */
    private fun command(command: String): View {
        val split = command.lastIndexOf(' ')
        val wrapped = if (split > 0) "${command.substring(0, split)} \\\n  ${command.substring(split + 1)}" else command
        val text = TextView(context).apply {
            text = command
            look(15.5f, look.ink)
            typeface = Typeface.MONOSPACE
            setHorizontallyScrolling(true)
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(text)
        }
        scroll.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val want = if (text.paint.measureText(command) <= v.width) command else wrapped
            if (text.text.toString() != want) v.post { text.text = want }
        }
        return context.card(scroll).apply {
            addView(context.button(str(R.string.remote_copy), icon = R.drawable.sym_inventory_2, small = true) { copy(command) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = context.dp(12) })
        }
    }

    /** Marked as a secret, which it holds. */
    private fun copy(command: String) {
        val clip = ClipData.newPlainText(str(R.string.distro_remote), command)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, R.string.remote_copied, Toast.LENGTH_SHORT).show()
    }

    private fun start() {
        if (starting) return
        val inst = InstallationStore(context).load(distro) ?: return
        if (!DistroLock.allows(context, inst)) return DistroLock.runWhenUnlocked(activity, inst) { start() }
        if (!ZeroTier.isReady(distro)) return ZtGate.runWhenConnected(activity, distro) { start() }
        val mode = Settings.remoteMode
        if (mode == Settings.REMOTE_MODE_RELAY) ZeroTier.routeAllNetworkFor(distro)?.let { net ->
            return Toast.makeText(context, str(R.string.zt_remote_relay_refused, net.label), Toast.LENGTH_LONG).show()
        }
        starting = true
        again()
        val idle = if (Settings.remoteIdleClose) Settings.REMOTE_IDLE_SECONDS else 0L
        val relay = Settings.remoteRelay.trim().ifEmpty { Settings.DEFAULT_REMOTE_RELAY }
        val loginKey = Settings.remoteLogin
        val keyUser = Settings.remoteKeyUser
        val pasted = Settings.remotePastedKey
        val app = context.applicationContext
        saving.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val transport = if (mode == Settings.REMOTE_MODE_RELAY) {
                        RemoteSession.Transport.Relay(relay)
                    } else {
                        val addresses = LocalNetwork.addresses(app, distro)
                        if (addresses.isEmpty()) throw IOException(app.getString(R.string.remote_no_local_network))
                        RemoteSession.Transport.Local(addresses)
                    }
                    val at = KeyHost.fromKey(loginKey)
                    val login = when {
                        at != null -> {
                            if (keyUser.isEmpty()) throw IOException(app.getString(R.string.remote_no_key_user, at.label))
                            RemoteSession.Login.Keys(at.fetch(keyUser), "${at.domain}/$keyUser")
                        }
                        loginKey == Settings.REMOTE_LOGIN_PASTE -> {
                            if (pasted.isBlank()) throw IOException(app.getString(R.string.remote_no_pasted_key))
                            RemoteSession.Login.Keys(pasted, "pasted key")
                        }
                        else -> RemoteSession.Login.Secret
                    }
                    RemoteSession.start(distro, RemoteSession.buildRequest(app, distro, transport, login, idle))
                } catch (e: Exception) {
                    // Fetching, spawning, no network; anything else is a bug, but a message beats a crash.
                    e.message ?: e.toString()
                }
            }
            starting = false
            if (error != null) Toast.makeText(app, error, Toast.LENGTH_LONG).show()
            if (!activity.isDestroyed) again()
        }
    }

    private fun again() {
        shown = null
        render(RemoteSession.state.value)
    }
}
