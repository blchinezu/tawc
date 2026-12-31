package me.phie.tawc.pages

import me.phie.tawc.levels.Level
import me.phie.tawc.levels.RunPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Ways] and [Route]: which page is on top, and where Back goes. */
class WaysTest {
    private val distro = Route.distro("d")
    private val app = Route.app("d", "zen")
    private val links = Route(Route.Kind.LINKS)

    @Test
    fun backFromAPlaceLeadsToTheApps() {
        val w = Ways()
        assertFalse(w.back(wide = false))
        w.go(Place.SETTINGS)
        w.open(links, fromList = false)
        assertEquals(links, w.top)
        assertTrue(w.back(false))
        assertEquals(Route.of(Place.SETTINGS), w.top)
        assertTrue(w.back(false))
        assertEquals(Place.APPS, w.place)
        assertFalse(w.back(false))
    }

    @Test
    fun aPageOfAnotherPlaceLeadsBackToWhereItWasOpened() {
        val w = Ways()
        w.open(app, fromList = false)
        w.open(distro, fromList = false)
        assertEquals(Place.DISTROS, w.place)
        val power = Route.run(Level.Distro("d"), RunPage.POWER)
        w.open(power, fromList = false)
        assertEquals(listOf(distro, power), w.stack)
        w.back(false)
        assertEquals(distro, w.top)
        w.back(false)
        assertEquals(Place.APPS, w.place)
        assertEquals(app, w.top)
    }

    @Test
    fun besideAListTheFirstPageStays() {
        val w = Ways(Place.SETTINGS)
        w.open(links, fromList = true)
        w.open(Route(Route.Kind.ABOUT), fromList = true)
        assertEquals(listOf(Route(Route.Kind.ABOUT)), w.stack)
        assertTrue(w.back(wide = true))
        assertEquals(Place.APPS, w.place)
    }

    @Test
    fun openingWhatIsOnTheWayGoesBackToIt() {
        val w = Ways(Place.DISTROS)
        w.open(distro, false)
        w.open(Route(Route.Kind.SYNC, "d"), false)
        w.open(distro, false)
        assertEquals(listOf(distro), w.stack)
        // On top of what is there, although it belongs elsewhere.
        w.push(app)
        assertEquals(Place.DISTROS, w.place)
        assertEquals(app, w.top)
    }

    @Test
    fun tappingThePlaceOneIsAtGoesToItsOwnPage() {
        val w = Ways(Place.DISTROS)
        w.open(distro, false)
        w.go(Place.APPS)
        w.go(Place.DISTROS)
        assertEquals(distro, w.top)
        w.go(Place.DISTROS)
        assertEquals(Route.of(Place.DISTROS), w.top)
    }

    @Test
    fun pagesOfWhatIsGoneAreGone() {
        val w = Ways()
        w.open(app, false)
        w.open(distro, false)
        w.dropAll { it.distro == "d" }
        assertEquals(Place.APPS, w.place)
        assertEquals(Route.of(Place.APPS), w.top)
        assertTrue(w.stacks.values.all { it.isEmpty() })
    }

    @Test
    fun savedAndRead() {
        val w = Ways()
        w.open(app, false)
        w.open(distro, false)
        val back = Ways.decode(w.encode())!!
        assertEquals(w.stacks, back.stacks)
        assertEquals(Place.DISTROS, back.place)
        assertEquals(Place.APPS, back.cameFrom)
        assertNull(Ways.decode("nonsense"))
        for (kind in Route.Kind.entries) Route(kind, "a", "b\"", "c").let { assertEquals(it, Route.decode(it.encode())) }
        assertNull(Route.decode("""["NO_SUCH_PAGE","","",""]"""))
        assertNull(Route.decode(null))
    }

    @Test
    fun whereTheThreePagesBelong() {
        assertEquals(Place.SETTINGS, Route.run(Level.Everywhere, RunPage.INPUT).place)
        assertEquals(Place.DISTROS, Route.run(Level.Distro("d"), RunPage.INPUT).place)
        assertEquals(Place.APPS, Route.run(Level.Tile("d", "e"), RunPage.INPUT).place)
        for (level in listOf(Level.Everywhere, Level.Distro("d"), Level.Tile("d", "e"))) assertEquals(level, Route.run(level, RunPage.POWER).level)
    }

    @Test
    fun searching() {
        assertTrue(SearchWords.matches("gui sc", "GUI scale scaling"))
        assertTrue(SearchWords.matches("F11", "bars f11"))
        assertFalse(SearchWords.matches("cale", "scale"))
        assertFalse(SearchWords.matches(" ", "scale"))
        // Every row of the three pages is found by some other word.
        for (line in me.phie.tawc.levels.RunLine.all) assertTrue(line.id, SearchWords.of(line).isNotEmpty())
    }
}
