package me.phie.tawc.debloat

import me.phie.tawc.debloat.AndroidApp.State
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DebloatLogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun app(pkg: String, state: State = State.ON, system: Boolean = true) = AndroidApp(pkg, "App $pkg", system, state)

    @Test
    fun remembersUntilUndone() {
        val log = DebloatLog(File(tmp.root, "sub/log.json"))
        assertEquals(emptyMap<String, DebloatLog.Entry>(), log.load())
        log.note(app("a"), AppAction.DISABLE, 5)
        log.note(app("b"), AppAction.UNINSTALL, 6)
        assertEquals(DebloatLog.Entry("a", AppAction.DISABLE, "App a", 5), log.load()["a"])
        log.note(app("a"), AppAction.UNINSTALL, 7)
        assertEquals(AppAction.UNINSTALL, log.load()["a"]?.action)
        log.note(app("a"), AppAction.RESTORE)
        assertEquals(setOf("b"), log.load().keys)
        // The user's own: disabled can be undone, uninstalled can't.
        log.note(app("own", system = false), AppAction.DISABLE)
        assertEquals(setOf("b", "own"), log.load().keys)
        log.note(app("own", system = false), AppAction.UNINSTALL)
        assertEquals(setOf("b"), log.load().keys)
        log.forget(listOf("b", "none"))
        assertEquals(emptySet<String>(), log.load().keys)
    }

    @Test
    fun aBrokenFileIsAnEmptyLog() {
        val f = File(tmp.root, "log.json").apply { writeText("{") }
        assertEquals(emptyMap<String, DebloatLog.Entry>(), DebloatLog(f).load())
    }

    @Test
    fun findsWhatCameBack() {
        val log = DebloatLog(File(tmp.root, "log.json"))
        for (p in listOf("a", "b", "c")) log.note(app(p), AppAction.UNINSTALL)
        val now = listOf(app("a"), app("b", State.REMOVED), app("c", State.DISABLED), app("d"))
        assertEquals(listOf("a"), DebloatLog.cameBack(log.load(), now).map { it.pkg })
    }
}
