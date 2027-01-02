package me.phie.tawc.launcher

import android.content.Context
import me.phie.tawc.R
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.group
import me.phie.tawc.ui.radioRow
import me.phie.tawc.ui.row

/** Asks which of [groups] the tile [name] (null: a new one) of the kind [kind] is to be in: one of the user's own, or null for its usual one. */
fun Context.pickGroup(name: String?, groups: List<TileGroup>, kind: TileGroup.Kind, on: String?, new: (() -> Unit)?, onPick: (String?) -> Unit) {
    val sheet = Sheet(this, getString(if (name == null) R.string.app_group else R.string.group_pick), name)
    val now = groups.firstOrNull { it.own && it.id == on }?.id ?: kind.id
    val rows = groups.filter { it.own || it.kind == kind }.map { g ->
        radioRow(g.title(this), if (g.own) null else getString(R.string.group_usual), g.id == now) {
            if (g.id != now) onPick(g.id.takeIf { g.own })
            sheet.close()
        }
    }
    val add = new?.let {
        row(getString(R.string.group_new), icon = R.drawable.sym_add) {
            sheet.close()
            it()
        }
    }
    sheet.add(group(*rows.toTypedArray(), add), if (name == null) 12 else 6)
    sheet.show()
}
