package me.phie.tawc.levels

import me.phie.tawc.GraphicsBackend
import me.phie.tawc.PointerEmulation
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.battery.PowerMode
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.KeyboardButtonMode
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.StartFullscreen
import me.phie.tawc.launcher.WebApp
import me.phie.tawc.terminal.TerminalChoices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelsTest {
    private val vulkan = GraphicsChoice.Vulkan
    private val cpu = GraphicsChoice.Backend(GraphicsBackend.CPU)

    private fun run(change: RunChoices) = Choices(run = change)

    private fun chain(vararg choices: Choices): Chain {
        val levels = listOf(Level.Everywhere, Level.Distro("d"), Level.Tile("d", "e"))
        val what = listOf(Layer.What.EVERYWHERE, Layer.What.DISTRO, Layer.What.TILE)
        return Chain(levels[choices.lastIndex], choices.mapIndexed { i, c -> Layer(levels[i], what[i], "", c) })
    }

    @Test
    fun theNearestLevelThatSaysSomethingCounts() {
        val c = chain(run(RunChoices(keepScreenOn = false)), run(RunChoices(keepScreenOn = true)), Choices())
        assertTrue(c.value(RunSetting.SCREEN_ON))
        assertEquals(Layer.What.DISTRO, c.from(RunSetting.SCREEN_ON)!!.what)
        assertFalse(c.isOwn(RunSetting.SCREEN_ON))
        // Nobody says anything: the default, from nowhere.
        assertNull(c.from(RunSetting.KEYBOARD_START))
        assertFalse(c.value(RunSetting.KEYBOARD_START))
    }

    @Test
    fun anOffCountsLikeAnOn() {
        val c = chain(Choices(), run(RunChoices(keepScreenOn = true, fullscreen = StartFullscreen.APP)), run(RunChoices(keepScreenOn = false, fullscreen = StartFullscreen.OFF)))
        assertFalse(c.value(RunSetting.SCREEN_ON))
        assertEquals(StartFullscreen.OFF, c.value(RunSetting.FULLSCREEN))
        assertTrue(c.isOwn(RunSetting.SCREEN_ON))
        assertTrue(c.value(RunSetting.SCREEN_ON, above = true))
        assertEquals(Layer.What.DISTRO, c.from(RunSetting.SCREEN_ON, above = true)!!.what)
    }

    @Test
    fun everySettingComesBackAsItWasSet() {
        fun <T : Any> check(s: RunSetting<T>) {
            val set = s.with(Choices(), s.default)
            assertEquals(s.id, s.default, s.get(set))
            assertNull(s.id, s.get(Choices()))
            assertEquals(s.id, Choices(), s.with(set, null))
        }
        for (s in RunSetting.all) check(s)
        assertEquals(RunSetting.all.size, RunSetting.all.map { it.id }.toSet().size)
    }

    @Test
    fun rowsOfEachKindOfTile() {
        val site = RunLine.on(RunPage.DISPLAY, TileKind.WEBSITE)
        assertFalse(site.any { it.main == RunSetting.GRAPHICS || it.main == RunSetting.TEXT })
        val terminal = RunLine.on(RunPage.DISPLAY, TileKind.TERMINAL)
        assertTrue(terminal.any { it.main == RunSetting.TEXT })
        assertFalse(terminal.any { it == RunLine.SCALE })
        assertEquals(emptyList<RunLine>(), RunLine.on(RunPage.INPUT, TileKind.TERMINAL))
        // A distro and all of TAWC have every row, each on one page.
        assertEquals(RunLine.all.size, RunPage.entries.sumOf { RunLine.on(it, null).size })
        assertEquals(RunLine.SCALE, RunLine.of("scale"))
        assertTrue(RunLine.SCALE.isIn(Choices(display = DisplaySettings(deskGuiScale = 1.5f))))
    }

    @Test
    fun runChoicesAsText() {
        val all = RunChoices(cpu, PointerEmulation.HOVER, false, KeyboardButtonMode.NEVER, StartFullscreen.OFF, false, true)
        assertEquals(all, RunChoices.fromJson(JSONObject(all.toJson().toString())))
        assertNull(RunChoices.fromJson(JSONObject("{}")))
        assertNull(RunChoices.fromJson(null))
        // From a newer TAWC: the level above counts.
        assertEquals(RunChoices(keepScreenOn = true), RunChoices.fromJson(JSONObject("""{"pointer":"telepathy","keepScreenOn":true,"pen":3}""")))
        assertEquals(all.copy(graphics = null), all.synced)
        assertEquals(RunChoices(graphics = cpu, keepScreenOn = true), all.withSynced(RunChoices(graphics = vulkan, keepScreenOn = true)))
        assertEquals(RunChoices(graphics = cpu), all.withSynced(null))
    }

    @Test
    fun everywhereAsText() {
        val e = Everywhere(BatterySettings(background = PowerMode.PAUSE), DisplaySettings(blurRecents = true), RunChoices(keyboardAtStart = true))
        assertEquals(e, Everywhere.parse(e.toJson().toString()))
        assertEquals(Everywhere(), Everywhere.parse(null))
        assertEquals(Everywhere(), Everywhere.parse("not json"))
    }

    @Test
    fun aTilesChoicesComeBackFromItsFields() {
        val c = Choices(
            BatterySettings(afterMinutes = 5), DisplaySettings(resolution = 75),
            RunChoices(vulkan, PointerEmulation.FULL, true, KeyboardButtonMode.ALWAYS, StartFullscreen.BARS, true, false),
        )
        val old = EntryFields(name = "A", hidden = true, zinkGpu = true)
        val f = c.into(old, terminal = false)
        assertEquals(c, Choices.of(f, terminal = false))
        assertEquals("A", f.name)
        assertNull(f.zinkGpu)
        assertEquals(EntryFields(name = "A", hidden = true), Choices().into(f, terminal = false))
    }

    @Test
    fun aTerminalWindowHasTwoUnderOtherNames() {
        val term = TerminalChoices(keysBar = false)
        val c = run(RunChoices(fullscreen = StartFullscreen.BARS, keepScreenOn = false))
        val f = c.into(EntryFields(term = term, fullscreen = "app"), terminal = true)
        assertEquals(term.copy(hideBars = true, keepScreenOn = false), f.term)
        // What its program would have without a terminal window stays.
        assertEquals("app", f.fullscreen)
        assertEquals(StartFullscreen.BARS, Choices.of(f, terminal = true).run.fullscreen)
        assertEquals(StartFullscreen.OFF, Choices.of(EntryFields(term = TerminalChoices(hideBars = false)), terminal = true).run.fullscreen)
        assertEquals(term, Choices().into(f, terminal = true).term)
    }

    @Test
    fun theOldGpuCheckboxReadsAsAChoice() {
        fun of(f: EntryFields, chromium: Boolean = false, driver: GraphicsBackend? = null) = Choices.of(f, false, chromium, driver).run.graphics
        assertEquals(GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS_ZINK), of(EntryFields(zinkGpu = true)))
        assertEquals(vulkan, of(EntryFields(zinkGpu = true), chromium = true))
        // Unticked meant the usual driver for Chromium, the default for others.
        assertEquals(cpu, of(EntryFields(zinkGpu = false), chromium = true, driver = GraphicsBackend.CPU))
        assertNull(of(EntryFields(zinkGpu = false)))
        assertEquals(cpu, of(EntryFields(graphics = "cpu", zinkGpu = true), chromium = true))
    }

    @Test
    fun whatAStartGets() {
        val site = LauncherEntry("s", "S", "", "x", false, "", web = WebApp("https://a.example/"))
        val zen = LauncherEntry("zen", "Zen", "", "zen", false, "", browser = true, pointer = "hover", keyboardAtStart = true)
        val everywhere = RunChoices(keepScreenOn = true, keyboardAtStart = false)
        val run = Levels.forLaunch(null, site, zen, everywhere)
        // A website's own rule is stronger than its browser's, which is stronger than what counts everywhere.
        assertEquals(PointerEmulation.NONE, run.pointer)
        assertEquals(true, run.keyboardAtStart)
        assertEquals(true, run.keepScreenOn)
        assertEquals(PointerEmulation.FULL, Levels.forLaunch(null, site.copy(pointer = "full"), zen, everywhere).pointer)
    }

    @Test
    fun aDistrosDriver() {
        assertEquals(GraphicsBackend.CPU, Levels.driverOf(RunChoices(graphics = cpu)))
    }
}
