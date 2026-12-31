package me.phie.tawc.keepass

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.lock.LockPasswordDialog
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle

/**
 * KeePassXC's databases in a distro, and for which of them a password is
 * saved, so that the fingerprint or the lock password opens them
 * (notes/keepassxc.md). From KeePassXC's page; saves by itself.
 */
class KeePassActivity : TawcActivity() {
    private var installId = ""
    private lateinit var form: LinearLayout
    private val store by lazy { KeePassStore.of(this, installId) }

    /** Once given, for as long as the screen is there. */
    private var key: ByteArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installId = intent.getStringExtra(EXTRA_ID).orEmpty()
        if (InstallationStore(this).load(installId) == null) return finish()
        val scaffold = buildChildScreen(getString(titleFor(this, installId)))
        form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scaffold.content.addView(ScrollView(this).apply { addView(form) }, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(scaffold.root)
    }

    override fun onResume() {
        super.onResume()
        show()
    }

    override fun onStop() {
        super.onStop()
        key = null
    }

    private fun show() {
        lifecycleScope.launch {
            val known = withContext(Dispatchers.IO) { KeePassXc.databases(InstallationStore(applicationContext).rootfsDir(installId)) }
            build(known, store.load(), store.lost())
        }
    }

    private fun build(known: List<KeePassXc.Known>, vault: KeePassVault?, lost: KeePassStore.Lost?) {
        form.removeAllViews()
        val behindFinger = isBehindFinger(this, vault)
        form.addView(subtitle(if (behindFinger) getString(R.string.keepass_intro_fingerprint) else getString(R.string.keepass_intro_password, WrongTries.MAX)))
        when (lost) {
            KeePassStore.Lost.FINGERPRINTS -> getString(R.string.keepass_lost_fingerprints)
            KeePassStore.Lost.PASSWORD -> getString(R.string.keepass_lost_password)
            KeePassStore.Lost.TRIES -> getString(R.string.keepass_lost_tries, WrongTries.MAX)
            null -> null
        }?.let { form.addView(note(it, look.warn).apply { setPadding(dp(6), 0, dp(6), dp(12)) }) }
        // KeePassXC forgets the older ones; a saved password stays until it is removed.
        val saved = vault?.databases.orEmpty()
        val all = known + saved.filter { s -> known.none { it.file == s.file } }.map { KeePassXc.Known(it.file, it.keyFile) }
        if (all.isEmpty()) form.addView(note(getString(R.string.keepass_none)).apply { setPadding(dp(6), 0, dp(6), 0) })
        for (db in all) databases(db, vault?.of(db.file))
        form.addView(note(getString(R.string.keepass_intro_stays)).apply { setPadding(dp(6), dp(16), dp(6), 0) })
    }

    /** One database: its file, and its password to type, change or remove. */
    private fun databases(db: KeePassXc.Known, saved: KeePassVault.Saved?) {
        val keyFile = db.keyFile.ifEmpty { saved?.keyFile.orEmpty() }
        form.addView(label(db.name))
        form.addView(
            group(
                row(
                    getString(if (saved == null) R.string.keepass_enter else R.string.keepass_change),
                    getString(
                        when {
                            saved == null -> R.string.keepass_not_saved
                            saved.refused -> R.string.keepass_refused
                            else -> R.string.keepass_saved
                        },
                    ),
                    R.drawable.sym_password,
                ) { enter(db.file, keyFile) }.apply { if (saved?.refused == true) detailColor = look.warn },
                if (saved == null) null else row(getString(R.string.keepass_remove), icon = R.drawable.sym_delete, danger = true) { remove(db.file) },
                row(
                    getString(R.string.keepass_file),
                    listOfNotNull(db.file, if (keyFile.isEmpty()) null else getString(R.string.keepass_key_file, keyFile)).joinToString("\n"), R.drawable.sym_description,
                ),
            ),
        )
    }

    /** Has KeePassXC's own tool try the password before it is saved. */
    private fun enter(file: String, keyFile: String) {
        val form = LockPasswordDialog.Form(this)
        if (keyFile.isNotEmpty()) form.text(getString(R.string.keepass_with_key_file, keyFile))
        val field = form.field(R.string.lock_password_hint)
        form.show<DatabaseLogin>(file.substringAfterLast('/'), R.string.action_save, field, { it?.let(::save) }) { finish ->
            val typed = DatabaseLogin(file, keyFile, field.value)
            work({ KeePassCheck.typed(typed) { KeePassCheck.check(applicationContext, installId, it) } }) { result ->
                when (result?.second) {
                    KeePassCheck.Fit.REFUSED -> field.fail(getString(R.string.keepass_wrong))
                    KeePassCheck.Fit.NO_FILE -> field.fail(getString(R.string.keepass_no_file))
                    KeePassCheck.Fit.NO_KEY_FILE -> field.fail(getString(R.string.keepass_no_key_file))
                    KeePassCheck.Fit.FITS -> finish(result.first)
                    KeePassCheck.Fit.LINES, KeePassCheck.Fit.UNKNOWN, null -> {
                        Toast.makeText(applicationContext, R.string.keepass_unchecked, Toast.LENGTH_LONG).show()
                        finish(result?.first ?: typed)
                    }
                }
            }
        }
    }

    private fun save(login: DatabaseLogin) = withVault { vault, key ->
        this.key = key
        store.save(vault.with(login, key))
        FingerprintKey.prune(applicationContext)
    }

    /** Needs no answer: it only drops. */
    private fun remove(file: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    store.update { it.without(file) }
                    FingerprintKey.prune(applicationContext)
                }.onFailure { Log.w("tawc", "keepassxc: $it") }
            }
            show()
        }
    }

    /** Runs [use] off the main thread with what is saved, once it was opened, or with a new one. */
    private fun withVault(use: (KeePassVault, ByteArray) -> Unit) {
        fun run(vault: () -> KeePassVault, key: ByteArray) {
            lifecycleScope.launch {
                val done = withContext(Dispatchers.IO) { runCatching { use(vault(), key) } }
                done.onFailure {
                    Log.w("tawc", "keepassxc: saving failed: ${it.javaClass.simpleName}")
                    Toast.makeText(applicationContext, R.string.keepass_save_failed, Toast.LENGTH_LONG).show()
                }
                show()
            }
        }
        val saved = store.load() ?: return newVault(::run)
        key?.let { return run({ saved }, it) }
        KeePassUnlock.ask(this, installId, getString(R.string.keepass_prompt_title), R.string.action_cancel) { answer ->
            when {
                answer is KeePassUnlock.Answer.Open -> run({ answer.opened.vault }, answer.opened.key)
                // It couldn't be read any more, and is gone.
                store.load() == null -> newVault(::run)
            }
        }
    }

    /** Behind the fingerprint where there is one, else behind the lock password. */
    private fun newVault(then: (() -> KeePassVault, ByteArray) -> Unit) {
        val key = Gcm.newKey()
        if (FingerprintKey.isUsable(this)) return then({ KeePassVault(FingerprintKey.lock(key)) }, key)
        LockPasswordDialog.askLong(this) { text -> if (text != null) then({ KeePassVault(store.lockWith(text, key)) }, key) }
    }

    companion object {
        private const val EXTRA_ID = "id"

        fun intent(context: Context, installId: String): Intent =
            Intent(context, KeePassActivity::class.java).putExtra(EXTRA_ID, installId)

        fun titleFor(context: Context, installId: String): Int =
            if (isBehindFinger(context, KeePassStore.of(context, installId).load())) R.string.keepass_title_fingerprint else R.string.keepass_title_password

        private fun isBehindFinger(context: Context, vault: KeePassVault?): Boolean =
            vault?.let { it.lock is KeePassVault.Lock.Fingerprint } ?: FingerprintKey.isUsable(context)
    }
}
