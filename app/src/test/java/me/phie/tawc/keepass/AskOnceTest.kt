package me.phie.tawc.keepass

import me.phie.tawc.keepass.KeePassXc.Shows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AskOnceTest {
    private var now = 0L
    private val asks = AskOnce { now }

    @Test fun onceForAStart() {
        asks.shown()
        assertFalse(asks.wants)
        asks.starts()
        assertTrue(asks.wants)
        asks.asked()
        asks.title(Shows.NOTHING)
        asks.title(Shows.LOCKED)
        assertFalse(asks.wants)
    }

    @Test fun againWhenItComesBackLocked() {
        asks.shown()
        asks.title(Shows.LOCKED)
        assertTrue(asks.wants)
        asks.asked()
        now += 60_000
        // Shown again after a dialog: still the same time on the screen.
        asks.shown()
        assertFalse(asks.wants)
        asks.hidden()
        assertFalse(asks.wants)
        asks.shown()
        assertTrue(asks.wants)
    }

    @Test fun notWhenItIsOpen() {
        asks.shown()
        asks.title(Shows.OTHER)
        asks.hidden()
        asks.shown()
        assertFalse(asks.wants)
    }

    @Test fun notWhenLockedInFront() {
        asks.shown()
        asks.title(Shows.OTHER)
        now += AskOnce.CATCH_UP_MS + 1
        asks.title(Shows.LOCKED)
        assertFalse(asks.wants)
        // Another title of the same, or a second database.
        asks.title(Shows.LOCKED)
        assertFalse(asks.wants)
        asks.hidden()
        asks.shown()
        assertTrue(asks.wants)
    }

    @Test fun whenItLocksItselfRightAfterComingBack() {
        asks.shown()
        asks.title(Shows.OTHER)
        now += 600_000
        asks.hidden()
        asks.shown()
        now += 300
        asks.title(Shows.LOCKED)
        assertTrue(asks.wants)
    }

    @Test fun lockedInTheBackground() {
        asks.shown()
        asks.title(Shows.OTHER)
        asks.hidden()
        now += 600_000
        asks.title(Shows.LOCKED)
        assertFalse(asks.wants)
        asks.shown()
        assertTrue(asks.wants)
    }
}
