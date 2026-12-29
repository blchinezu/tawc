package me.phie.tawc.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.ChoiceDropdown
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.primaryButton
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp
import java.io.File

/** Picks a folder of a distro as its programs see it, for sync: [GuestFolder]. */
class GuestFolderActivity : TawcActivity() {
    private val store by lazy { InstallationStore(this) }
    private lateinit var installs: List<Installation>
    private lateinit var inst: Installation
    private var path = "/root"
    private lateinit var label: TextView
    private lateinit var note: TextView
    private lateinit var list: LinearLayout
    private lateinit var use: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = savedInstanceState ?: intent.extras ?: Bundle()
        installs = store.list().filter { it.state == Installation.State.READY && it.method == TawcrootMethod.KEY }
        inst = installs.firstOrNull { it.id == saved.getString(EXTRA_DISTRO) } ?: installs.firstOrNull() ?: return finish()
        path = saved.getString(EXTRA_PATH) ?: path

        val scaffold = buildChildScreen(getString(R.string.sync_folder_title))
        val pad = (12 * resources.displayMetrics.density).toInt()
        if (installs.size > 1) {
            val items = installs.map { ChoiceDropdown.Item(it.id, DistroRegistry.displayLabel(it)) }
            scaffold.content.addView(
                ChoiceDropdown(this, items, inst.id) { id -> open(installs.first { it.id == id }) }.view,
                verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad),
            )
        }
        label = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.MONOSPACE
        }
        scaffold.content.addView(label, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        note = TextView(this).apply { textSize = 13f }
        scaffold.content.addView(note, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = pad / 2))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scaffold.content.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        scaffold.content.addView(tonalButton(getString(R.string.sync_folder_new), ::askNew), verticalLp(MATCH_PARENT, WRAP_CONTENT))
        use = primaryButton(getString(R.string.dir_picker_use)) {
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_DISTRO, inst.id).putExtra(EXTRA_PATH, path))
            finish()
        }
        scaffold.content.addView(use, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        setContentView(scaffold.root)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::inst.isInitialized) outState.putString(EXTRA_DISTRO, inst.id)
        outState.putString(EXTRA_PATH, path)
    }

    private fun open(other: Installation) {
        inst = other
        path = "/root"
        render()
    }

    private fun place(p: String) = GuestPaths.resolve(store.rootfsDir(inst.id), inst.externalBinds, p)

    private fun render() {
        label.text = path
        list.removeAllViews()
        note.text = ""
        use.isEnabled = false
        // What is in a locked distro shows once it is unlocked.
        if (!DistroLock.allows(this, inst)) {
            list.addView(row(getString(R.string.sync_folder_unlock)) { DistroLock.runWhenUnlocked(this, inst) { render() } })
            return
        }
        if (path != "/") list.addView(row("..") { go(path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }) })
        val place = place(path)
        val bind = place?.bind
        note.text = when {
            bind == null -> ""
            bind.readOnly -> getString(R.string.sync_paused_read_only)
            AllFilesAccess.requiresGrant(bind.hostPath) && !AllFilesAccess.granted() -> getString(R.string.sync_paused_access)
            else -> getString(R.string.sync_folder_bind)
        }
        use.isEnabled = path != "/" && place?.dir?.isDirectory == true && bind?.readOnly != true
        val dir = if (path == "/") store.rootfsDir(inst.id) else place?.dir
        val prefix = path.trimEnd('/')
        // Binds may lie on folders the distro itself doesn't have yet.
        val binds = inst.externalBinds.map { it.guestPath.trimEnd('/') }.filter { it.substringBeforeLast('/') == prefix }.map { it.substringAfterLast('/') }
        val names = dir?.listFiles { f -> f.isDirectory }.orEmpty().map { it.name }.filter { !(path == "/" && it in HIDDEN) }
        for (n in (names + binds).distinct().sortedWith(compareBy({ it.startsWith(".") }, { it.lowercase() }))) {
            list.addView(row("$n/") { go("$prefix/$n") })
        }
        if (names.isEmpty() && binds.isEmpty()) list.addView(row(getString(R.string.dir_picker_empty), null))
    }

    private fun go(to: String) {
        path = to
        render()
    }

    private fun askNew() {
        val field = EditText(this).apply { isSingleLine = true }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sync_folder_new)
            .setView(LinearLayout(this).apply {
                val p = (20 * resources.displayMetrics.density).toInt()
                setPadding(p, p / 2, p, 0)
                addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_add) { _, _ ->
                val name = field.text.toString().trim()
                val parent = place(path)?.dir
                val dir = parent?.let { File(it, name) }
                if (name.isEmpty() || '/' in name || name.startsWith(".") || dir == null || !(dir.isDirectory || dir.mkdir())) {
                    Toast.makeText(this, R.string.sync_folder_new_failed, Toast.LENGTH_LONG).show()
                } else {
                    go("${path.trimEnd('/')}/$name")
                }
            }
            .show()
    }

    private fun row(text: String, onClick: (() -> Unit)?): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(pad / 2, pad, pad / 2, pad)
        if (onClick == null) return@apply
        typeface = Typeface.MONOSPACE
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        setBackgroundResource(tv.resourceId)
        setOnClickListener { onClick() }
    }

    companion object {
        private const val EXTRA_DISTRO = "distro"
        private const val EXTRA_PATH = "path"
        private val HIDDEN = setOf("proc", "sys", "dev", "run", "tmp")

        fun intent(context: Context, start: GuestFolder): Intent = Intent(context, GuestFolderActivity::class.java)
            .putExtra(EXTRA_DISTRO, start.distro).putExtra(EXTRA_PATH, start.path)

        fun picked(data: Intent?): GuestFolder? {
            return GuestFolder(data?.getStringExtra(EXTRA_DISTRO) ?: return null, data.getStringExtra(EXTRA_PATH) ?: return null)
        }
    }
}
