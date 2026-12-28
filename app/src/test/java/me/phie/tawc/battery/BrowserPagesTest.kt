package me.phie.tawc.battery

import me.phie.tawc.battery.BrowserReport.Page
import me.phie.tawc.battery.BrowserReport.Window
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPagesTest {
    private fun page(window: Int, pid: Int, group: Long = pid.toLong(), origin: Int = pid) = Page(window, pid, group, origin, false)

    @Test
    fun parsesWhatTheBrowserSends() {
        val line = """{"windows":[[1,"",false],[2,"tawc:app:chat",true]],"inUse":true,"pages":[[1,4377,34,1,false],[2,4427,36,3,true],[0,9,40,5,false]]}"""
        val report = BrowserReport.parse(line)!!
        assertEquals(listOf(Window(1, "", false), Window(2, "tawc:app:chat", true)), report.windows)
        assertEquals(Page(2, 4427, 36, 3, true), report.pages[1])
        assertEquals(true, report.inUse)
        assertEquals(false, BrowserReport.parse("""{"windows":[[1,"",false]],"inUse":false,"pages":[]}""")!!.inUse)
        assertNull(BrowserReport.parse("""{"bye":true}"""))
        assertNull(BrowserReport.parse("""{"windows":[[1]],"pages":[]}"""))
        assertNull(BrowserReport.parse("nonsense"))
        assertNull(BrowserReport.parse("""{"reloaded":3}"""))
        assertEquals(3, BrowserReport.reloaded("""{"reloaded":3}"""))
        assertNull(BrowserReport.reloaded(line))
        assertNull(BrowserReport.reloaded("""{"reloaded":null}"""))
    }

    private val open = BrowserReport(listOf(Window(1, "", false), Window(2, "chat", true), Window(3, "", true)), emptyList())

    @Test
    fun androidKnowsWhichSiteIsOnScreen() {
        assertEquals(setOf(2), BrowserPages.visible(open, mapOf("chat" to true), 2, 0))
        assertEquals(setOf(1, 3), BrowserPages.visible(open, mapOf("chat" to false), 2, 2))
    }

    @Test
    fun aSiteWithoutItsWindowYetCountsAsVisible() {
        assertEquals(setOf(2), BrowserPages.visible(open, emptyMap(), 2, 0))
    }

    @Test
    fun ofSeveralNormalWindowsTheBrowserSaysWhichIsHidden() {
        assertEquals(setOf(1), BrowserPages.visible(open, mapOf("chat" to false), 2, 1))
        // Both on screen for Android, the browser hasn't noticed yet.
        assertEquals(setOf(1, 3), BrowserPages.visible(open, mapOf("chat" to false), 2, 2))
        // It says of more windows that they are hidden than Android does.
        val late = open.copy(windows = open.windows.map { it.copy(hidden = true) })
        assertEquals(setOf(1, 3), BrowserPages.visible(late, mapOf("chat" to false), 2, 1))
        // Hidden for Android, whatever the browser says.
        assertEquals(emptySet<Int>(), BrowserPages.visible(open, mapOf("chat" to false), 2, 0))
    }

    @Test
    fun aSiteWaitsForTheSignInWindowItOpened() {
        val report = open.copy(pages = listOf(page(1, 10, group = 7), page(2, 11, group = 7), page(3, 12), page(3, 13).copy(inUse = true)))
        assertTrue(BrowserPages.inUse(report, 2, visible = setOf(1)))
        assertFalse(BrowserPages.inUse(report, 2, visible = setOf(3)))
        // On screen itself, it waits for nobody.
        assertFalse(BrowserPages.inUse(report, 2, visible = setOf(1, 2)))
        assertTrue(BrowserPages.inUse(report, 3, visible = emptySet()))
    }

    @Test
    fun aPageThatIsReplacedStandsStillUnlessOthersNeedItsProcess() {
        val report = open.copy(pages = listOf(page(1, 10), page(2, 11), page(2, 12), page(2, 10), page(2, 13), page(0, 13), page(3, 14).copy(inUse = true)))
        assertEquals(setOf(11, 12), BrowserPages.only(report, 2))
        assertEquals(emptySet<Int>(), BrowserPages.only(report, 3))
        assertEquals(emptySet<Int>(), BrowserPages.only(report, 9))
    }

    private fun levels(pages: List<Page>, vararg of: Pair<Int, Level>) = BrowserPages.processes(BrowserReport(emptyList(), pages), of.toMap())

    @Test
    fun aProcessRunsForTheWindowThatNeedsItMost() {
        val pages = listOf(page(1, 10), page(2, 11), page(2, 10, group = 5, origin = 5), page(3, 12))
        assertEquals(
            mapOf(10 to Level.NORMAL, 11 to Level.PAUSED, 12 to Level.SLICED),
            levels(pages, 1 to Level.NORMAL, 2 to Level.PAUSED, 3 to Level.SLICED),
        )
    }

    @Test
    fun aSignInWindowKeepsTheSiteThatOpenedItRunning() {
        val pages = listOf(page(1, 10, group = 7), page(2, 11, group = 7), page(2, 12))
        assertEquals(
            mapOf(10 to Level.PAUSED, 11 to Level.PAUSED, 12 to Level.PAUSED),
            levels(pages, 1 to Level.PAUSED, 2 to Level.PAUSED),
        )
        assertEquals(
            mapOf(10 to Level.NORMAL, 11 to Level.NORMAL, 12 to Level.PAUSED),
            levels(pages, 1 to Level.NORMAL, 2 to Level.PAUSED),
        )
    }

    @Test
    fun theSameSiteInARunningWindowKeepsAPausedOneFromStandingStill() {
        val pages = listOf(page(1, 10, origin = 3), page(2, 11, origin = 3), page(2, 12))
        assertEquals(
            mapOf(10 to Level.NORMAL, 11 to Level.SLICED, 12 to Level.PAUSED),
            levels(pages, 1 to Level.NORMAL, 2 to Level.PAUSED),
        )
    }

    @Test
    fun pagesOfNoKnownWindowRun() {
        assertEquals(mapOf(10 to Level.NORMAL), levels(listOf(page(0, 10)), 1 to Level.PAUSED))
    }

    @Test
    fun aWindowToBeClosedStandsStillUntilThen() {
        assertEquals(mapOf(10 to Level.PAUSED), levels(listOf(page(1, 10)), 1 to Level.CLOSED))
    }
}
