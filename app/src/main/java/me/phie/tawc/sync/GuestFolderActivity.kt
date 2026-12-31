package me.phie.tawc.sync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import java.io.File
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pick
import me.phie.tawc.ui.row
import me.phie.tawc.ui.type
import me.phie.tawc.ui.verticalLp

/** Picks a folder of a distro as its programs see it, for sync: [GuestFolder]. */
class GuestFolderActivity : TawcActivity() {
    private val store by lazy { InstallationStore(this) }
    private lateinit var installs: List<Installation>
    private lateinit var inst: Installation
    private var path = "/root"
    private lateinit var distro: Row
    private lateinit var label: TextView
    private lateinit var note: TextView
    private lateinit var list: RowGroup
    private lateinit var use: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val saved = savedInstanceState ?: intent.extras ?: Bundle()
        installs = store.list().filter { it.state == Installation.State.READY && it.method == TawcrootMethod.KEY }
        inst = installs.firstOrNull { it.id == saved.getString(EXTRA_DISTRO) } ?: installs.firstOrNull() ?: return finish()
        path = saved.getString(EXTRA_PATH) ?: path

        val scaffold = buildChildScreen(getString(R.string.sync_folder_title))
        distro = row(getString(R.string.sync_folder_of), icon = R.drawable.sym_deployed_code) {
            pick(getString(R.string.sync_folder_of), null, installs.map { DistroRegistry.displayLabel(it) to null }, installs.indexOf(inst)) { open(installs[it]) }
        }
        if (installs.size > 1) scaffold.content.addView(group(distro), verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(12)))
        label = TextView(this).apply {
            look(15f, look.ink)
            typeface = Typeface.MONOSPACE
            setPadding(dp(6), 0, dp(6), dp(4))
        }
        scaffold.content.addView(label, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        note = note("").apply { setPadding(dp(6), 0, dp(6), dp(4)) }
        scaffold.content.addView(note, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(6)))
        list = RowGroup(this)
        scaffold.content.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        scaffold.content.addView(button(getString(R.string.sync_folder_new), ButtonKind.TEXT, R.drawable.sym_add) { askNew() }, verticalLp(MATCH_PARENT, WRAP_CONTENT))
        use = button(getString(R.string.dir_picker_use), ButtonKind.MAIN) {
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
        distro.detail = DistroRegistry.displayLabel(inst)
        label.text = path
        list.removeAllViews()
        note.text = ""
        use.isEnabled = false
        // What is in a locked distro shows once it is unlocked.
        if (!DistroLock.allows(this, inst)) {
            list.add(row(getString(R.string.sync_folder_unlock), icon = R.drawable.sym_lock) { DistroLock.runWhenUnlocked(this, inst) { render() } })
            return
        }
        if (path != "/") list.add(row("..", icon = R.drawable.sym_arrow_back) { go(path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }) })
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
            list.add(row(n, icon = R.drawable.sym_folder) { go("$prefix/$n") })
        }
        if (names.isEmpty() && binds.isEmpty()) list.add(row(getString(R.string.dir_picker_empty)))
    }

    private fun go(to: String) {
        path = to
        render()
    }

    private fun askNew() {
        type(getString(R.string.sync_folder_new), path, "") { typed ->
            val name = typed.trim()
            val dir = place(path)?.dir?.let { File(it, name) }
            if (name.isEmpty() || '/' in name || name.startsWith(".") || dir == null || !(dir.isDirectory || dir.mkdir())) {
                Toast.makeText(this, R.string.sync_folder_new_failed, Toast.LENGTH_LONG).show()
            } else {
                go("${path.trimEnd('/')}/$name")
            }
        }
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
