package me.phie.tawc.pages

import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.phie.tawc.BuildConfig
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.ChrootMethod
import me.phie.tawc.install.DistroColor
import me.phie.tawc.install.Distros
import me.phie.tawc.install.EnabledMethods
import me.phie.tawc.install.ExternalBind
import me.phie.tawc.install.ImportActivity
import me.phie.tawc.install.InstallMethodInfoActivity
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationService
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.LabelValidation
import me.phie.tawc.install.ManageBindsActivity
import me.phie.tawc.install.ProotMethod
import me.phie.tawc.install.Su
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.ops.LogScreenActivity
import me.phie.tawc.ui.ButtonKind
import me.phie.tawc.ui.DoorSize
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.ask
import me.phie.tawc.ui.button
import me.phie.tawc.ui.door
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.heading
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pickOnly
import me.phie.tawc.ui.radioRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle
import me.phie.tawc.ui.switchRow
import org.json.JSONArray

/**
 * A new distro: which one, its name and color, and what it may see of Android.
 * It is also what TAWC shows as long as there is none. Only the button installs.
 */
class SetupPage(host: PageHost, route: Route) : Page(host, route) {
    private val store = InstallationStore(host.activity)
    private val distros: List<Distro> = DistroRegistry.availableForHost()
    private val first = Distros.now(host.activity).isEmpty()
    private lateinit var scroll: PageColumn
    private lateinit var install: MaterialButton
    private lateinit var folders: Row
    private val nameGroup by lazy { RowGroup(context) }
    private val nameError by lazy { context.note("", context.look.bad).apply { setPadding(dp(6), dp(8), dp(6), 0) } }
    private val bootstraps by lazy { LinearLayout(context).apply { orientation = LinearLayout.VERTICAL } }

    private val pickFolders = asks("folders", ActivityResultContracts.StartActivityForResult()) { result ->
        val json = result.data?.getStringExtra(ManageBindsActivity.EXTRA_BINDS)
        if (result.resultCode == Activity.RESULT_OK && json != null) {
            draft.folders = runCatching { ExternalBind.fromJsonArray(JSONArray(json)) }.getOrDefault(emptyList())
            show()
        }
    }

    /** A started import replaces this page, like a started install. */
    private val import = asks("import", ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) leave() }

    /** What is chosen so far; the page is made again when the window changes. */
    private class Draft {
        var distro: String? = null
        /** Null: the distro's usual one. */
        var name: String? = null
        var color: DistroColor? = null
        var folders: List<ExternalBind> = emptyList()
        var ando = true
        var others = false
        var method: String = EnabledMethods.keys.firstOrNull() ?: TawcrootMethod.KEY
        /** Null: the one the distro supports. Release builds have no other. */
        var bootstrap: String? = null
        var proxy = BuildConfig.DEBUG
    }

    override fun create(): View {
        val first = !hasBack && Distros.now(context).isEmpty()
        // All there is then, so in the middle.
        scroll = if (!first) column() else PageColumn(context, 20, 20, 560).apply {
            (column.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
        }
        if (hasBack) {
            scroll.add(topBar(str(R.string.distros_add)))
        } else if (!first) {
            // Beside the others.
            scroll.add(context.heading(str(R.string.distros_add)))
        } else {
            scroll.column.addView(
                ImageView(context).apply { setImageResource(R.drawable.ic_launcher_foreground) },
                LinearLayout.LayoutParams(context.dp(112), context.dp(112)).also { it.setMargins(-context.dp(14), context.dp(26), 0, 0) },
            )
            scroll.add(context.heading(str(R.string.setup_title)))
            scroll.add(context.subtitle(str(R.string.setup_sub)))
        }
        if (distros.isEmpty()) {
            scroll.add(context.note(str(R.string.install_no_supported_distro)), 10)
            return scroll
        }
        if (distros.none { it.key == draft.distro }) draft.distro = distros.first().key
        scroll.add(systems(), 6)
        scroll.add(context.label(str(R.string.distro_name_color)))
        scroll.add(nameGroup)
        scroll.add(nameError)
        scroll.add(context.label(str(R.string.setup_later)))
        folders = context.row(str(R.string.distro_folders), icon = R.drawable.sym_folder_shared, go = true) {
            pickFolders.launch(ManageBindsActivity.intentForResult(activity, ExternalBind.toJsonArray(draft.folders).toString()))
        }
        scroll.add(context.group(
            folders.takeIf { AllFilesAccess.declared(context) },
            context.switchRow(str(R.string.distro_ando), str(R.string.distro_ando_detail), R.drawable.sym_android, draft.ando) { draft.ando = it },
        ))
        development()
        install = context.button(str(R.string.action_install), ButtonKind.MAIN) { begin() }
        scroll.add(install, 24)
        scroll.add(context.button(str(R.string.distros_import), ButtonKind.TEXT) { import.launch(Intent(activity, ImportActivity::class.java)) }, 6)
        show()
        return scroll
    }

    override fun onShow() {
        if (::install.isInitialized) show()
    }

    private val chosen: Distro get() = distros.first { it.key == draft.distro }

    private fun systems(): View {
        val rows = ArrayList<Row>()
        val group = RowGroup(context)
        fun radio(d: Distro): Row {
            lateinit var row: Row
            row = context.radioRow(d.displayName, if (d.about == 0) str(R.string.install_distro_other_note) else str(d.about), d.key == draft.distro) {
                if (draft.distro != d.key) draft.bootstrap = null
                draft.distro = d.key
                rows.pickOnly(row)
                show()
            }
            rows += row
            return row
        }
        val (main, other) = distros.partition { it.supported }
        main.forEach { group.add(radio(it)) }
        fun more() = other.forEach { group.add(radio(it)) }
        if (draft.others || main.isEmpty() || other.any { it.key == draft.distro }) {
            more()
        } else if (other.isNotEmpty()) {
            lateinit var show: Row
            show = context.row(str(R.string.setup_others), str(R.string.install_distro_other_note), R.drawable.sym_expand_more) {
                draft.others = true
                group.removeView(show)
                more()
            }
            group.add(show)
        }
        return group
    }

    /** What only development builds have a choice of. */
    private fun development() {
        if (EnabledMethods.onlyOne && !BuildConfig.DEBUG) return
        scroll.add(context.label(str(R.string.setup_development), if (EnabledMethods.onlyOne) null else str(R.string.install_help_methods)) {
            activity.startActivity(Intent(activity, InstallMethodInfoActivity::class.java))
        })
        if (!EnabledMethods.onlyOne) scroll.add(choice(EnabledMethods.keys.map {
            it to when (it) {
                TawcrootMethod.KEY -> str(R.string.install_method_tawcroot_recommended)
                ProotMethod.KEY -> str(R.string.install_method_proot)
                ChrootMethod.KEY -> str(R.string.install_method_chroot_requires_root)
                else -> it
            }
        }, draft.method) {
            draft.method = it
            show()
        })
        scroll.add(bootstraps, 8)
        if (BuildConfig.DEBUG) scroll.add(context.group(context.switchRow(str(R.string.install_use_cache_proxy), on = draft.proxy) { draft.proxy = it }), 8)
    }

    private fun choice(options: List<Pair<String, String>>, now: String, pick: (String) -> Unit): View {
        val rows = ArrayList<Row>()
        for ((key, name) in options) {
            lateinit var row: Row
            row = context.radioRow(name, null, key == now) {
                rows.pickOnly(row)
                pick(key)
            }
            rows += row
        }
        return context.group(*rows.toTypedArray())
    }

    private var bootstrapsOf: String? = null

    private fun showBootstraps() {
        if (bootstrapsOf == draft.distro) return
        bootstrapsOf = draft.distro
        bootstraps.removeAllViews()
        val flavors = chosen.bootstrapFlavors.keys
        if (flavors.size < 2) return
        bootstraps.addView(choice(flavors.map { it.id to it.id }, draft.bootstrap ?: chosen.supportedFlavor.id) { draft.bootstrap = it }, LinearLayout.LayoutParams(MATCH_PARENT, -2))
    }

    /** The typed name, or the distro's usual one with a number behind it where that is taken. */
    private fun name(): String {
        draft.name?.let { return it }
        val usual = chosen.defaultLabel
        return (1..99).asSequence().map { if (it == 1) usual else "$usual $it" }.firstOrNull { LabelValidation.check(context, store, it).id != null } ?: usual
    }

    private fun color(): DistroColor = draft.color ?: DistroColor.next(Distros.now(context).map { DistroColor.of(it) })

    private fun show() {
        val name = name()
        val color = color()
        val check = LabelValidation.check(context, store, name)
        nameGroup.set(listOf(
            context.row(name.ifEmpty { "?" }, str(R.string.setup_name_detail)) {
                DistroPage.nameAndColor(activity, name(), color()) { n, c ->
                    draft.name = n.takeIf { it.isNotEmpty() && it != chosen.defaultLabel }
                    draft.color = c
                    show()
                }
            }.leading(context.doorView(context.door(color, name.ifEmpty { "?" }), DoorSize.M)),
        ))
        nameError.visibility = if (check.id == null) View.VISIBLE else View.GONE
        nameError.text = if (check.id == null) check.message else ""
        // Only tawcroot has them.
        folders.visibility = if (draft.method == TawcrootMethod.KEY) View.VISIBLE else View.GONE
        folders.detail = if (draft.folders.isEmpty()) str(R.string.setup_folders_none) else context.resources.getQuantityString(R.plurals.distro_folders_count, draft.folders.size, draft.folders.size)
        if (!EnabledMethods.onlyOne || BuildConfig.DEBUG) showBootstraps()
        install.isEnabled = check.id != null
    }

    private fun begin() {
        if (draft.method != ChrootMethod.KEY) return start()
        // Asks for root, and waits for the answer.
        install.isEnabled = false
        scope.launch {
            val root = withContext(Dispatchers.IO) { Su.rootAvailable() }
            show()
            if (root) start() else Toast.makeText(context, R.string.install_root_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun start() {
        val name = name().trim()
        val id = LabelValidation.check(context, store, name).id ?: return
        val folders = draft.folders.takeIf { draft.method == TawcrootMethod.KEY && AllFilesAccess.declared(context) }
        // Without the permission the first start in it would fail, minutes into the install.
        if (folders != null && AllFilesAccess.requiresGrant(folders) && !AllFilesAccess.granted()) {
            context.ask(str(R.string.install_binds_grant_title), str(R.string.install_binds_grant_message), str(R.string.install_binds_grant_grant)) {
                AllFilesAccess.openSettings(activity)
            }
            return
        }
        InstallationService.startInstall(
            context, id, draft.method, draft.distro, name, PROXY.takeIf { draft.proxy && BuildConfig.DEBUG },
            folders?.let { ExternalBind.toJsonArray(it).toString() }, draft.ando, draft.bootstrap, color().key,
        )
        OpenDistro.set(id)
        activity.startActivity(LogScreenActivity.intentFor(activity, "install:$id"))
        leave()
    }

    private fun leave() {
        draft = Draft()
        if (!hasBack) return
        host.drop(route)
        host.go(Place.APPS)
    }

    private companion object {
        const val PROXY = "http://127.0.0.1:8080/proxy/"
        private var draft = Draft()
    }
}
