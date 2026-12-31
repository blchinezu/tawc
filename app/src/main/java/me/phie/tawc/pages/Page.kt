package me.phie.tawc.pages

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.PageColumn
import me.phie.tawc.ui.TopBar
import me.phie.tawc.ui.isWide

/** What shows [Page]s: TAWC's home, or a screen with one of them ([PageActivity]). */
interface PageHost {
    val activity: TawcActivity

    /** Lists and their details are side by side. */
    val wide: Boolean

    /** What the details beside the list of [place] show, on a wide window. */
    fun shownBeside(place: Place): Route?

    /** Shows [route] on top of [from]. */
    fun open(route: Route, from: Page?)

    /** Leaves the page on top. */
    fun back()

    /** Goes to [place] as if its button was tapped. */
    fun go(place: Place)

    /** Forgets [route] and what was opened from it: what it is about is gone. */
    fun drop(route: Route)
}

/**
 * One page (notes/home.md). Made when first shown, kept while it is in the
 * way back, and made again from its [route] when the window turns wide or
 * narrow, or after TAWC was ended.
 */
abstract class Page(val host: PageHost, val route: Route) {
    val activity: TawcActivity get() = host.activity
    protected val context: Context get() = host.activity
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var made: View? = null
    private val launchers = ArrayList<ActivityResultLauncher<*>>()

    /** Whether its top bar has an arrow back; set before it is shown first. */
    var hasBack = true

    val view: View get() = made ?: create().also { made = it }

    /** On the screen, with TAWC in front. */
    var isShown = false
        private set

    protected abstract fun create(): View

    /** It came on the screen, or TAWC came back in front. */
    protected open fun onShow() {}
    protected open fun onHide() {}
    protected open fun onDestroy() {}

    /** What is shown beside it changed ([PageHost.shownBeside]). */
    open fun onBeside() {}

    /** True: Back did something on the page itself. */
    open fun onBack(): Boolean = false

    /** A key nobody wanted. */
    open fun onKey(event: KeyEvent): Boolean = false

    internal fun shown(shown: Boolean) {
        if (isShown == shown) return
        isShown = shown
        if (shown) onShow() else onHide()
    }

    internal fun destroy() {
        shown(false)
        onDestroy()
        launchers.forEach { it.unregister() }
        scope.cancel()
        (made?.parent as? ViewGroup)?.removeView(made)
    }

    protected fun open(route: Route) = host.open(route, this)

    protected fun back() = host.back()

    protected fun str(id: Int, vararg args: Any?): String = if (args.isEmpty()) activity.getString(id) else activity.getString(id, *args)

    /** Runs [each] for what [flow] gives, as long as the page lives. */
    protected fun <T> follow(flow: Flow<T>, each: suspend (T) -> Unit) {
        scope.launch { flow.collect { each(it) } }
    }

    /** Asks Android or another app for something. Call it from the constructor: the answer may come to a page that was made again. */
    protected fun <I, O> asks(name: String, contract: ActivityResultContract<I, O>, answer: (O) -> Unit): ActivityResultLauncher<I> =
        activity.activityResultRegistry.register(route.encode() + name, contract) { answer(it) }.also { launchers += it }

    /** [asks] for a helper of the page. */
    internal fun <I, O> asking(name: String, contract: ActivityResultContract<I, O>, answer: (O) -> Unit): ActivityResultLauncher<I> = asks(name, contract, answer)

    /** The usual scrolling column of a page. */
    protected fun column(): PageColumn = if (host.wide && context.isWide) PageColumn(context, 20, 28, 680) else PageColumn(context)

    protected fun topBar(title: CharSequence, sub: CharSequence? = null): TopBar =
        TopBar(context, title, sub, if (hasBack) ({ if (!onBack()) host.back() }) else null)
}
