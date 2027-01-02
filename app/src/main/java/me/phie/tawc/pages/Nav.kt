package me.phie.tawc.pages

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import me.phie.tawc.MainActivity
import me.phie.tawc.TawcActivity
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.dpf
import me.phie.tawc.ui.isWide
import me.phie.tawc.ui.look
import org.json.JSONArray

/**
 * Which page is where, and the way back. Pure but for [Bundle]: [Nav] puts it
 * on the screen.
 */
class Ways(var place: Place = Place.APPS) {
    /** What was opened from each place's own page, the latest last. */
    val stacks: Map<Place, ArrayList<Route>> = Place.entries.associateWith { ArrayList() }

    /** Where Back goes once [place] has nothing more to leave. */
    var cameFrom: Place? = null

    val stack: ArrayList<Route> get() = stacks.getValue(place)

    val top: Route get() = stack.lastOrNull() ?: Route.of(place)

    /** [fromList]: tapped in the list beside the details, which show it alone then. */
    fun open(route: Route, fromList: Boolean) {
        if (Place.entries.any { it.name == route.kind.name }) return go(route.place!!)
        val target = route.place ?: place
        if (target != place) {
            cameFrom = place
            place = target
            stack.clear()
        } else if (fromList) {
            stack.clear()
        }
        push(route)
    }

    /** On top of what is there, wherever it belongs. */
    fun push(route: Route) {
        val at = stack.indexOf(route)
        if (at >= 0) while (stack.size > at + 1) stack.removeAt(stack.lastIndex) else stack.add(route)
    }

    /** False: there is nothing to go back to. */
    fun back(wide: Boolean): Boolean {
        // Beside a list the first page of the details isn't something to leave.
        val keeps = if (wide && (place == Place.DISTROS || place == Place.SETTINGS)) 1 else 0
        if (stack.size > keeps) {
            stack.removeAt(stack.lastIndex)
            if (stack.isEmpty()) cameFrom?.let { leave(it) }
            return true
        }
        cameFrom?.let {
            stack.clear()
            leave(it)
            return true
        }
        if (place == Place.APPS) return false
        place = Place.APPS
        return true
    }

    private fun leave(to: Place) {
        place = to
        cameFrom = null
    }

    fun go(to: Place) {
        cameFrom = null
        // Tapping the place one is at goes to its own page.
        if (place == to) stack.clear()
        place = to
    }

    fun drop(route: Route) {
        for (s in stacks.values) {
            val at = s.indexOf(route)
            if (at >= 0) while (s.size > at) s.removeAt(s.lastIndex)
        }
        if (stack.isEmpty()) cameFrom?.let { leave(it) }
    }

    /** Drops every page about something [gone]. */
    fun dropAll(gone: (Route) -> Boolean) {
        for (s in stacks.values) s.firstOrNull(gone)?.let(::drop)
    }

    fun encode(): String = JSONArray().apply {
        put(place.name)
        put(cameFrom?.name ?: "")
        for (p in Place.entries) put(JSONArray(stacks.getValue(p).map { it.encode() }))
    }.toString()

    companion object {
        fun decode(text: String?): Ways? = runCatching {
            val a = JSONArray(text ?: return null)
            Ways(Place.valueOf(a.getString(0))).apply {
                cameFrom = Place.entries.firstOrNull { it.name == a.getString(1) }
                Place.entries.forEachIndexed { i, p ->
                    val s = a.getJSONArray(i + 2)
                    for (k in 0 until s.length()) Route.decode(s.getString(k))?.let { stacks.getValue(p).add(it) }
                }
            }
        }.getOrNull()
    }
}

/**
 * Shows the pages of [ways]: one at a time on a narrow window; from
 * [me.phie.tawc.ui.WIDE_DP] on a place's list with its details beside it, and
 * an app's or group's page beside the apps.
 */
class Nav(
    override val activity: TawcActivity,
    /** The four places; false: a screen with one page and what is opened from it. */
    private val places: Boolean,
    private val make: (PageHost, Route) -> Page,
) : PageHost {
    var ways = Ways()
    override var wide = activity.isWide && places
        private set

    /** What the details show before anything was picked; null: nothing. */
    var usual: (Place) -> Route? = { null }

    /** After every change, for the bar. */
    var onChanged: () -> Unit = {}

    /** With one page: whether that has an arrow back. */
    var firstHasBack = true

    /** With one page: when that is left. */
    var onEmpty: () -> Unit = {}

    private class Slot(val frame: FrameLayout) {
        var page: Page? = null
    }

    val root = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private var main = slot()
    private var list = slot()
    private var side = slot()
    private val made = LinkedHashMap<Route, Page>()
    private var resumed = false

    init {
        layout()
    }

    private fun slot() = Slot(FrameLayout(activity))

    private fun layout() {
        root.removeAllViews()
        root.addView(list.frame, LinearLayout.LayoutParams(activity.dp(392), MATCH_PARENT))
        root.addView(main.frame, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        root.addView(View(activity).apply { setBackgroundColor(look.line) }, LinearLayout.LayoutParams(activity.dp(1).coerceAtLeast(1), MATCH_PARENT))
        root.addView(side.frame, LinearLayout.LayoutParams(activity.dp(430), MATCH_PARENT))
    }

    override fun shownBeside(place: Place): Route? = if (!wide) null else ways.stacks.getValue(place).firstOrNull() ?: usual(place)

    override fun open(route: Route, from: Page?) {
        val list = from != null && wide && from === this.list.page || from != null && from.route.kind == Route.Kind.APPS && wide
        if (places) ways.open(route, fromList = list) else ways.push(route)
        render(forward = true)
    }

    /** Goes to [route] from outside: with nothing before it but its place's own page. */
    fun show(route: Route) {
        val place = Place.entries.firstOrNull { Route.of(it) == route }
        ways.go(place ?: route.place ?: ways.place)
        ways.stack.clear()
        if (place == null) ways.stack.add(route)
        render()
    }

    override fun back() {
        if (!goBack()) onEmpty()
    }

    /** The system's Back; false: nothing to go back to. */
    fun onBack(): Boolean {
        val top = if (side.page != null && side.frame.visibility == View.VISIBLE) side.page else main.page
        if (top?.onBack() == true) return true
        return goBack()
    }

    private fun goBack(): Boolean {
        if (!places) {
            if (ways.stack.size <= 1) return false
            ways.stack.removeAt(ways.stack.lastIndex)
        } else if (!ways.back(wide)) {
            return false
        }
        render(forward = false)
        return true
    }

    override fun go(place: Place) {
        if (!places) {
            activity.startActivity(MainActivity.pageIntent(activity, Route.of(place)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return onEmpty()
        }
        val same = ways.place == place && ways.stack.isEmpty()
        ways.go(place)
        render(forward = null)
        if (same) (main.page?.view as? androidx.core.widget.NestedScrollView)?.smoothScrollTo(0, 0)
    }

    override fun drop(route: Route) {
        ways.drop(route)
        if (!places && ways.stack.isEmpty()) return onEmpty()
        render(forward = false)
    }

    fun dropAll(gone: (Route) -> Boolean) {
        ways.dropAll(gone)
        if (!places && ways.stack.isEmpty()) return onEmpty()
        render(forward = null)
    }

    /** The bar with the places belongs on the screen. */
    val atPlace: Boolean get() = places && ways.stack.isEmpty()

    /** The page that has the most room, or the one last opened. */
    val current: Page? get() = if (side.frame.visibility == View.VISIBLE) side.page else main.page

    val shownPages: List<Page> get() = listOfNotNull(list.page, main.page, side.page)

    fun page(kind: Route.Kind): Page? = shownPages.firstOrNull { it.route.kind == kind }

    /** The window has another size. */
    fun sizeChanged() {
        val now = activity.isWide && places
        if (now == wide) return
        wide = now
        reset()
        render(forward = null)
    }

    private fun reset() {
        for (s in listOf(list, main, side)) {
            s.page?.shown(false)
            s.page = null
            s.frame.removeAllViews()
        }
        made.values.toList().forEach { it.destroy() }
        made.clear()
    }

    /** Puts [ways] on the screen. [forward]: which way it seems to move; null: it doesn't. */
    fun render(forward: Boolean? = null) {
        val stack = ways.stack
        val place = ways.place
        var inList: Route? = null
        var inMain: Route
        var inSide: Route? = null
        if (!wide) {
            inMain = if (places) ways.top else stack.last()
        } else if (place == Place.DISTROS || place == Place.SETTINGS) {
            inList = Route.of(place)
            inMain = stack.lastOrNull() ?: usual(place) ?: Route.of(place)
            if (inMain == inList) inList = null
        } else if (place == Place.APPS && stack.firstOrNull()?.besideApps == true) {
            inMain = Route.of(place)
            inSide = stack.last()
        } else {
            inMain = ways.top
        }
        val firstBeside = stack.firstOrNull() ?: usual(place)
        put(list, inList, back = false, null)
        put(main, inMain, back = if (inList != null) inMain != firstBeside else if (places) stack.isNotEmpty() else firstHasBack || stack.size > 1, forward)
        put(side, inSide, back = true, forward)
        // The line beside the side pane.
        root.getChildAt(2).visibility = side.frame.visibility
        shownPages.forEach { it.onBeside() }
        val kept = ways.stacks.values.flatten().toSet() + Place.entries.map(Route::of) + shownPages.map { it.route }
        for ((route, page) in made.entries.toList()) if (route !in kept) {
            made.remove(route)
            page.destroy()
        }
        onChanged()
    }

    private fun put(slot: Slot, route: Route?, back: Boolean, forward: Boolean?) {
        slot.frame.visibility = if (route == null) View.GONE else View.VISIBLE
        if (route == null) {
            slot.page?.shown(false)
            slot.page = null
            slot.frame.removeAllViews()
            return
        }
        val old = slot.page
        if (old != null && old.route == route) return old.shown(resumed)
        old?.shown(false)
        slot.frame.removeAllViews()
        val page = made[route] ?: make(this, route).also {
            it.hasBack = back
            made[route] = it
        }
        slot.page = page
        val view = page.view
        (view.parent as? FrameLayout)?.removeView(view)
        slot.frame.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.animate().cancel()
        view.alpha = 1f
        view.translationX = 0f
        if (forward != null && old != null) {
            view.alpha = 0f
            view.translationX = activity.dpf(if (forward) 28f else -28f)
            view.animate().alpha(1f).translationX(0f).setDuration(170).start()
        }
        page.shown(resumed)
    }

    fun resume() {
        resumed = true
        shownPages.forEach { it.shown(true) }
    }

    fun pause() {
        resumed = false
        shownPages.forEach { it.shown(false) }
    }

    fun destroy() = reset()

    fun save(out: Bundle) = out.putString(KEY, ways.encode())

    fun restore(from: Bundle?): Boolean {
        ways = Ways.decode(from?.getString(KEY)) ?: return false
        return true
    }

    private companion object {
        const val KEY = "tawc.pages"
    }
}
