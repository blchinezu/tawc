package me.phie.tawc.sync

import me.phie.tawc.DeskFullscreen
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.battery.BatterySettings
import me.phie.tawc.battery.DisplaySettings
import me.phie.tawc.install.Installation
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.levels.RunChoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSyncTest {
    private fun minutes(n: Int) = DistroSettings(BatterySettings(afterMinutes = n))
    private fun merge(here: DistroSettings, at: Long, item: SyncItem?, applied: Applied?, remote: SyncItem?, now: Long = 1000) =
        SettingsSync.merge(here, at, item, applied, remote, "me", now)

    @Test
    fun withoutChoicesNothingIsSaid() {
        val r = merge(DistroSettings(), 5, null, null, null)
        assertNull(r.item)
        assertNull(r.applied)
        assertFalse(r.changed || r.sent)
    }

    @Test
    fun theFirstTimeBothSidesArePutTogether() {
        val theirs = SyncItem(10, "other", """{"battery":{"afterMinutes":30,"newer":1}}""")
        val r = merge(DistroSettings(BatterySettings(afterMinutes = 5, forceClose = true), blurRecents = true), 5, null, null, theirs)
        assertEquals(DistroSettings(BatterySettings(afterMinutes = 30, forceClose = true), blurRecents = true), r.settings)
        assertTrue(r.changed && r.sent)
        // What only a newer TAWC knows stays in it.
        assertEquals("""{"battery":{"afterMinutes":30,"forceClose":true,"newer":1},"blurRecents":true}""", r.item!!.data)
        val same = merge(DistroSettings(), 5, null, null, theirs)
        assertEquals(theirs, same.item)
        assertEquals(minutes(30), same.settings)
        assertFalse(same.sent)
    }

    @Test
    fun theLaterChangeWins() {
        val first = merge(minutes(30), 5, null, null, null, now = 100)
        // Changed here at 200, seen only at 1000; there at 300.
        val there = SyncItem(300, "other", """{"battery":{"afterMinutes":10}}""")
        assertEquals(minutes(10), merge(minutes(20), 200, first.item, first.applied, there).settings)
        val here = merge(minutes(20), 400, first.item, first.applied, there)
        assertEquals(minutes(20), here.settings)
        assertEquals(400L, here.item!!.time)
        assertTrue(here.sent)
    }

    @Test
    fun cutOffAfterTakingAChangeItIsntSentBack() {
        val first = merge(minutes(30), 5, null, null, null, now = 100)
        val there = SyncItem(300, "other", """{"battery":{"afterMinutes":10}}""")
        val r = merge(minutes(10), 900, first.item, first.applied, there)
        assertEquals(there, r.item)
        assertEquals(there.version, r.applied!!.version)
        assertFalse(r.changed || r.sent)
    }

    @Test
    fun theGraphicsDriverStays() {
        val cpu = GraphicsChoice.Backend(GraphicsBackend.CPU)
        val inst = Installation.corruptMarker("d", null).copy(run = RunChoices(graphics = cpu, keepScreenOn = false))
        val here = DistroSettings.of(inst)
        assertEquals(DistroSettings(run = RunChoices(keepScreenOn = false)), here)
        assertEquals(here, DistroSettings.fromJson(here.toJson()))
        assertEquals(RunChoices(graphics = cpu, penAsMouse = true), DistroSettings(run = RunChoices(penAsMouse = true)).into(inst).run)
        // From a TAWC without them.
        assertEquals(RunChoices(graphics = cpu), minutes(30).into(inst).run)
        assertNull(minutes(30).into(inst.copy(run = RunChoices(keepScreenOn = true))).run)
    }

    @Test
    fun whatFitsOneScreenStays() {
        val inst = Installation.corruptMarker("d", null).copy(
            battery = BatterySettings(afterMinutes = 1), display = DisplaySettings(guiScale = 1.75f, minRate = 60, blurRecents = true, deskFullscreen = DeskFullscreen.OFF),
        )
        val new = minutes(30).into(inst)
        assertEquals(BatterySettings(afterMinutes = 30), new.battery)
        assertEquals(DisplaySettings(guiScale = 1.75f, minRate = 60), new.display)
        assertEquals(minutes(30), DistroSettings.of(new))
        assertNull(DistroSettings().into(inst.copy(display = DisplaySettings(blurRecents = true))).display)
        val bars = DistroSettings(deskFullscreen = DeskFullscreen.BARS)
        assertEquals(bars, DistroSettings.fromJson(bars.toJson()))
        assertEquals(DisplaySettings(guiScale = 1.75f, minRate = 60, deskFullscreen = DeskFullscreen.BARS), bars.into(inst).display)
    }
}
