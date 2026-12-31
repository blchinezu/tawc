package me.phie.tawc.pages

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.look

/** Keeps [v] clear of Android's bars, a display's cutouts and the on-screen keyboard, over the page's color. */
fun TawcActivity.fitWindow(v: View) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    v.setBackgroundColor(look.bg)
    ViewCompat.setOnApplyWindowInsetsListener(v) { view, insets ->
        val b = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
        )
        view.setPadding(b.left, b.top, b.right, b.bottom)
        insets
    }
}

/**
 * One page as a screen of its own, for what comes from outside TAWC's home: a
 * notification, a home screen icon, a window. A subclass names the page.
 */
abstract class PageActivity : TawcActivity() {
    protected lateinit var nav: Nav
        private set

    /** The page this was started for; null: finish at once. */
    protected abstract fun route(intent: Intent): Route?

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nav = Nav(this, places = false, ::makePage)
        if (!nav.restore(savedInstanceState)) nav.ways.stack.add(route(intent) ?: return finish())
        nav.onEmpty = ::finish
        val root = FrameLayout(this)
        root.addView(nav.root)
        setContentView(root)
        fitWindow(root)
        onBackPressedDispatcher.addCallback(this) { if (!nav.onBack()) finish() }
        nav.render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val route = route(intent) ?: return
        nav.ways.stack.clear()
        nav.ways.stack.add(route)
        nav.render()
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) nav.resume()
    }

    override fun onPause() {
        nav.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        nav.save(outState)
    }

    override fun onDestroy() {
        nav.destroy()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = nav.current?.onKey(event) == true || super.onKeyDown(keyCode, event)
}

/** Any page as a screen of its own. */
class AnyPageActivity : PageActivity() {
    override fun route(intent: Intent): Route? = Route.decode(intent.getStringExtra(EXTRA_ROUTE))

    companion object {
        private const val EXTRA_ROUTE = "route"

        fun intent(context: Context, route: Route): Intent =
            Intent(context, AnyPageActivity::class.java).putExtra(EXTRA_ROUTE, route.encode())
    }
}
