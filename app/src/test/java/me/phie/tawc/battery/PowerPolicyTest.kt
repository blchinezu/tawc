package me.phie.tawc.battery

import me.phie.tawc.battery.PowerPolicy.Decision
import me.phie.tawc.battery.PowerPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyTest {
    private val min = 60_000L
    private val hidden = State(visible = false, inUse = false, idleSince = 1000)

    private fun decide(
        state: State,
        now: Long,
        settings: BatterySettings? = null,
        charging: Boolean = false,
    ) = PowerPolicy.decide(BatteryRules.of(settings), charging, state, now)

    @Test
    fun `the defaults pause after ten seconds and close after an hour`() {
        assertEquals(Decision(Level.NORMAL), decide(hidden.copy(visible = true), 99 * min))
        assertEquals(Decision(Level.NORMAL, 11_000), decide(hidden, 10_999))
        assertEquals(Decision(Level.PAUSED, 1000 + 60 * min), decide(hidden, 11_000))
        assertEquals(Decision(Level.PAUSED, 1000 + 60 * min), decide(hidden, 999 + 60 * min))
        assertEquals(Decision(Level.CLOSED), decide(hidden, 1000 + 60 * min))
    }

    @Test
    fun `back after ten seconds it was due to be paused, whether or not a timer ran`() {
        fun due(
            now: Long,
            settings: BatterySettings? = null,
            lastUse: Long = 0,
            inUse: Boolean = false,
            charging: Boolean = false,
            unpluggedAt: Long = 0,
            soundDevice: Boolean = false,
        ) = PowerPolicy.wasDue(BatteryRules.of(settings), charging, 1000, lastUse, unpluggedAt, inUse, soundDevice, now)
        assertFalse(due(10_999))
        assertTrue(due(11_000))
        // A night asleep: due to be closed, but still there.
        assertTrue(due(600 * min))
        // Sound until just now, and a minute after it ended.
        assertFalse(due(5 * min, inUse = true))
        assertFalse(due(5 * min, lastUse = 5 * min - 59_000))
        assertTrue(due(5 * min, lastUse = 4 * min))
        assertFalse(due(5 * min, soundDevice = true))
        assertFalse(due(5 * min, BatterySettings(background = PowerMode.THROTTLED)))
        assertFalse(due(5 * min, BatterySettings(background = PowerMode.NORMAL, after = PowerMode.NORMAL)))
        val battery = BatterySettings(onlyOnBattery = true)
        assertFalse(due(5 * min, battery, charging = true))
        assertFalse(due(5 * min, battery, unpluggedAt = 5 * min - 5000))
        assertTrue(due(5 * min, battery, unpluggedAt = 4 * min))
    }

    @Test
    fun `a call or sound holds it`() {
        assertEquals(Decision(Level.NORMAL), decide(hidden.copy(inUse = true), 99 * min))
    }

    @Test
    fun `throttled in front stays throttled in the background until its mode starts`() {
        val s = BatterySettings(foreground = PowerMode.THROTTLED)
        assertEquals(Decision(Level.SLOW), decide(hidden.copy(visible = true), 0, s))
        assertEquals(Decision(Level.SLOW, 11_000), decide(hidden, 5000, s))
        assertEquals(Decision(Level.SLOW), decide(hidden.copy(inUse = true), 99 * min, s))
    }

    @Test
    fun `no change keeps the background mode forever`() {
        val s = BatterySettings(background = PowerMode.THROTTLED, after = PowerMode.NORMAL)
        assertEquals(Decision(Level.SLICED), decide(hidden, 999 * min, s))
    }

    @Test
    fun `everything off never asks to be called again`() {
        val s = BatterySettings(background = PowerMode.NORMAL, after = PowerMode.NORMAL)
        assertEquals(Decision(Level.NORMAL), decide(hidden, 999 * min, s))
    }

    @Test
    fun `only on battery`() {
        val s = BatterySettings(foreground = PowerMode.THROTTLED, onlyOnBattery = true)
        assertEquals(Decision(Level.NORMAL), decide(hidden, 99 * min, s, charging = true))
        assertEquals(Decision(Level.CLOSED), decide(hidden, 99 * min, s, charging = false))
        assertEquals(Decision(Level.CLOSED), decide(hidden, 99 * min, charging = true))
    }

    @Test
    fun `an app that stayed open when asked to close is only paused`() {
        assertEquals(Decision(Level.PAUSED), decide(hidden.copy(refusedClose = true), 99 * min))
    }

    @Test
    fun `a sound device is slowed down at most`() {
        assertEquals(Decision(Level.SLOW), decide(hidden.copy(soundDevice = true), 99 * min))
        val off = BatterySettings(background = PowerMode.NORMAL, after = PowerMode.NORMAL)
        assertEquals(Decision(Level.NORMAL), decide(hidden.copy(soundDevice = true), 99 * min, off))
    }

    @Test
    fun `a sound device goes soon after the last app that used it`() {
        fun after(state: PowerPolicy.State, decision: Decision, now: Long) =
            PowerPolicy.afterCompany(decision, state, goesAt = 5000, now = now)
        // Hidden for long already: still not before its time.
        assertEquals(Decision(Level.PAUSED, 5000), after(hidden, Decision(Level.CLOSED), 4000))
        assertEquals(Decision(Level.NORMAL, 4500), after(hidden, Decision(Level.NORMAL, 4500), 4000))
        assertEquals(Decision(Level.CLOSED), after(hidden, Decision(Level.PAUSED, 9000), 5000))
        val now = Decision(Level.NORMAL)
        assertEquals(now, after(hidden.copy(inUse = true), now, 9000))
        assertEquals(now, after(hidden.copy(visible = true), now, 9000))
        assertEquals(Decision(Level.PAUSED), after(hidden.copy(refusedClose = true), Decision(Level.PAUSED), 9000))
    }

    @Test
    fun `the longer wait after a call also holds back a short close`() {
        val s = BatterySettings(afterMinutes = 1, after = PowerMode.CLOSE)
        val state = hidden.copy(settleMs = 2 * min)
        assertEquals(Decision(Level.NORMAL, 1000 + 2 * min), decide(state, 1000 + min, s))
        assertEquals(Decision(Level.CLOSED), decide(state, 1000 + 2 * min, s))
    }
}
