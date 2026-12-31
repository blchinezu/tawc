package me.phie.tawc.licenses

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import me.phie.tawc.R
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.buildChildScreen
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.group
import me.phie.tawc.ui.note
import me.phie.tawc.ui.row
import me.phie.tawc.ui.subtitle

/**
 * Index of the app's licensing: a short notice, then one tappable row
 * per license family, each opening a [LicenseSectionActivity].
 *
 * The full attribution text runs to hundreds of KB. Presented as a
 * single page it is unnavigable, so the generator groups components by
 * license family and this screen shows only the ~14 group headings.
 */
class LicensesActivity : TawcActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scaffold = buildChildScreen(getString(R.string.title_licenses))
        val doc = LicenseDoc.load(this)

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (paragraph in doc.intro) column.addView(subtitle(paragraph))
        // Not a link: this is there to be read offline.
        column.addView(note(doc.sourceUrl).apply { setTextIsSelectable(true); setPadding(dp(6), 0, dp(6), dp(14)) })
        column.addView(group(*doc.sections.mapIndexed { index, section ->
            row(section.title, section.subtitle, go = true) {
                startActivity(Intent(this, LicenseSectionActivity::class.java).putExtra(LicenseSectionActivity.EXTRA_SECTION, index))
            }
        }.toTypedArray()))

        scaffold.content.addView(
            ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                addView(column, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
        )
        setContentView(scaffold.root)
    }
}
