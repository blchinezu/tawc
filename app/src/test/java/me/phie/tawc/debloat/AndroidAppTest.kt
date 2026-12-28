package me.phie.tawc.debloat

import me.phie.tawc.debloat.AndroidApp.Rating
import me.phie.tawc.debloat.AndroidApp.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidAppTest {
    private fun app(
        pkg: String, state: State = State.ON, system: Boolean = true, rating: Rating = Rating.RECOMMENDED,
        kept: AndroidApp.Kept? = null, label: String = pkg, description: String = "",
    ) = AndroidApp(pkg, label, system, state, rating = rating, kept = kept, description = description)

    @Test
    fun offersWhatFitsTheState() {
        assertEquals(listOf(AppAction.DISABLE, AppAction.UNINSTALL), AppAction.offered(listOf(app("a"))))
        assertEquals(listOf(AppAction.UNINSTALL, AppAction.ENABLE), AppAction.offered(listOf(app("a", State.DISABLED))))
        assertEquals(listOf(AppAction.RESTORE), AppAction.offered(listOf(app("a", State.REMOVED))))
        assertEquals(AppAction.entries, AppAction.offered(State.entries.map { app(it.name, it) }))
        // Dangerous ones too: those only get a warning.
        assertEquals(listOf(AppAction.DISABLE, AppAction.UNINSTALL), AppAction.offered(listOf(app("a", rating = Rating.UNSAFE))))
        assertEquals(emptyList<AppAction>(), AppAction.offered(listOf(app("tawc", kept = AndroidApp.Kept.TAWC))))
    }

    @Test
    fun saysWhetherItWorked() {
        fun ok(a: AppAction) = State.entries.filter(a::worked)
        assertEquals(listOf(State.DISABLED, State.REMOVED), ok(AppAction.DISABLE))
        assertEquals(listOf(State.REMOVED), ok(AppAction.UNINSTALL))
        assertEquals(listOf(State.ON), ok(AppAction.ENABLE))
        assertEquals(listOf(State.ON, State.DISABLED), ok(AppAction.RESTORE))
    }

    @Test
    fun warnsOfTheWorst() {
        val all = Rating.entries.map { app(it.name, rating = it) }
        assertEquals(Warning.UNSAFE, Warning.of(AppAction.DISABLE, all))
        assertEquals(Warning.EXPERT, Warning.of(AppAction.DISABLE, all.filter { it.rating != Rating.UNSAFE }))
        assertEquals(Warning.UNKNOWN, Warning.of(AppAction.DISABLE, listOf(app("a"), app("b", rating = Rating.UNKNOWN))))
        assertNull(Warning.of(AppAction.DISABLE, listOf(app("a"))))
        assertEquals(Warning.UNINSTALL, Warning.of(AppAction.UNINSTALL, listOf(app("a"))))
        assertEquals("UNSAFE EXPERT ADVANCED UNKNOWN RECOMMENDED", all.sortedByDescending { it.risk }.joinToString(" ") { it.pkg })
        assertEquals(0, app("own", system = false, rating = Rating.UNKNOWN).risk)
        // Nobody rates the user's own apps, and undoing is always fine.
        assertNull(Warning.of(AppAction.DISABLE, listOf(app("own", system = false, rating = Rating.UNKNOWN))))
        assertEquals(Warning.UNINSTALL, Warning.of(AppAction.UNINSTALL, listOf(app("own", system = false, rating = Rating.UNKNOWN))))
        assertNull(Warning.of(AppAction.ENABLE, all))
        assertNull(Warning.of(AppAction.RESTORE, all))
    }

    @Test
    fun filters() {
        val apps = listOf(
            app("a.safe", label = "Sound"), app("b.off", State.DISABLED, label = "Off"), app("c.gone", State.REMOVED, label = "Gone"),
            app("d.own", system = false, rating = Rating.UNKNOWN, label = "Mine"), app("e.risky", rating = Rating.UNSAFE, label = "Core", description = "The sound of it"),
        )
        fun of(f: AppFilter, q: String = "") = AppFilter.apply(apps, f, q).map { it.pkg[0] }.joinToString("")
        assertEquals("abcde", of(AppFilter.ALL))
        assertEquals("a", of(AppFilter.SAFE))
        assertEquals("abce", of(AppFilter.SYSTEM))
        assertEquals("d", of(AppFilter.OWN))
        assertEquals("b", of(AppFilter.DISABLED))
        assertEquals("c", of(AppFilter.REMOVED))
        assertEquals("ae", of(AppFilter.ALL, " sound "))
        assertEquals("c", of(AppFilter.ALL, "c.go"))
        // A name that starts with it comes first.
        assertEquals(listOf("Core", "Record"), AppFilter.apply(listOf(app("x", label = "Record"), app("y", label = "Core")), AppFilter.ALL, "co").map { it.label })
    }

    @Test
    fun readsTheList() {
        val list = DebloatList.parse(
            """{"com.a": {"list": "Oem", "description": " One.\n", "dependencies": [], "neededBy": ["com.b"], "labels": [], "removal": "Recommended"},
                "com.b": {"list": "Oem", "description": "", "neededBy": [], "removal": "Unsafe"}, "com.c": {"removal": "New word"}}""",
        )
        assertEquals(DebloatList.Entry(Rating.RECOMMENDED, "One.", listOf("com.b")), list["com.a"])
        assertEquals(Rating.UNSAFE, list["com.b"]?.rating)
        assertEquals(Rating.UNKNOWN, list["com.c"]?.rating)
    }
}
