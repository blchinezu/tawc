package me.phie.tawc.notify

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectDelayTest {
    private val delay = ReconnectDelay()

    @Test
    fun atOnceThenSlowerNeverEnding() {
        delay.connected(0)
        assertEquals(listOf(0L, 1_000, 5_000, 30_000, 300_000, 300_000, 300_000), List(7) { delay.next(10L + it) })
    }

    /** Losses hours apart are each answered at once. */
    @Test
    fun aConnectionThatHeldStartsOver() {
        var now = 0L
        repeat(10) {
            delay.connected(now)
            now += ReconnectDelay.SETTLED_MS
            assertEquals(0, delay.next(now))
        }
    }

    /** Dropped right after every connect: no busy loop. */
    @Test
    fun aConnectionThatDoesNotHoldSlowsDown() {
        delay.connected(0)
        assertEquals(0, delay.next(100))
        delay.connected(110)
        assertEquals(1_000, delay.next(200))
        delay.connected(1_300)
        assertEquals(5_000, delay.next(1_400))
        delay.connected(6_500)
        assertEquals(0, delay.next(6_500 + ReconnectDelay.SETTLED_MS))
    }
}
