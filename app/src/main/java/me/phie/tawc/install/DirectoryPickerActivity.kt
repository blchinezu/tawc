package me.phie.tawc.install

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.button
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.look
import me.phie.tawc.ui.row
import me.phie.tawc.ui.verticalLp

/**
 * Minimal in-app directory browser over real filesystem paths, used by
 * the manage-binds screen to pick an [ExternalBind.hostPath]. Browses
 * with the app's own credentials (the whole point is that the app has
 * all-files access — see notes/external-binds.md), deliberately not
 * SAF: a `content://` tree URI has no path tawcroot could bind.
 *
 * Unreadable directories still render (with a note) and can still be
 * picked — the default `/` bind is exactly such a partially-readable
 * tree, and DAC/SELinux opacity at browse time doesn't predict what
 * in-rootfs processes will be able to do with subpaths.
 */
class DirectoryPickerActivity : TawcActivity() {

    private lateinit var scaffold: me.phie.tawc.ui.Scaffold
    private lateinit var pathLabel: TextView
    private lateinit var list: RowGroup
    private var currentPath: File = Environment.getExternalStorageDirectory()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = savedInstanceState?.getString(KEY_PATH)
            ?: intent?.getStringExtra(EXTRA_START)
        currentPath = File(start ?: Environment.getExternalStorageDirectory().absolutePath)
        if (!currentPath.isDirectory) currentPath = File("/")

        scaffold = buildChildScreen(getString(R.string.title_directory_picker))
        pathLabel = TextView(this).apply {
            look(15f, look.ink)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(6), 0, dp(6), 0)
        }
        scaffold.content.addView(pathLabel, verticalLp(MATCH_PARENT, WRAP_CONTENT, bottomMargin = dp(10)))
        list = RowGroup(this)
        scaffold.content.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        scaffold.content.addView(
            button(getString(R.string.dir_picker_use), ButtonKind.MAIN) {
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_PATH, currentPath.absolutePath))
                finish()
            },
            verticalLp(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = dp(12) },
        )

        setContentView(scaffold.root)
        renderDir()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PATH, currentPath.absolutePath)
    }

    private fun renderDir() {
        pathLabel.text = currentPath.absolutePath
        list.removeAllViews()
        currentPath.parentFile?.let { parent -> list.add(row("..", icon = R.drawable.sym_arrow_back) { go(parent) }) }
        val folders = currentPath.listFiles { f -> f.isDirectory }?.sortedBy { it.name }
        when {
            folders == null -> list.add(row(getString(R.string.dir_picker_unreadable)))
            folders.isEmpty() -> list.add(row(getString(R.string.dir_picker_empty)))
            else -> for (d in folders) list.add(row(d.name, icon = R.drawable.sym_folder) { go(d) })
        }
    }

    private fun go(to: File) {
        currentPath = to
        renderDir()
    }

    companion object {
        const val EXTRA_START = "start"
        const val EXTRA_PATH = "path"
        private const val KEY_PATH = "tawc.dirpicker.path"

        fun intentFor(context: Context, start: String?): Intent =
            Intent(context, DirectoryPickerActivity::class.java).apply {
                if (!start.isNullOrEmpty()) putExtra(EXTRA_START, start)
            }
    }
}
