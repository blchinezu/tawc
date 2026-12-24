package me.phie.tawc.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTest {
    private var us = 0
    private var low = false
    private var works = true
    private val opened = ArrayList<FakeSpeaker>()
    private val playback = Playback(
        open = { fast -> if (works) FakeSpeaker(fast).also { opened += it } else null },
        wantsLowLatency = { low },
        nowUs = { us },
    )

    /** Takes [period] frames at the start and every [period] frames of time. */
    private inner class FakeSpeaker(val fast: Boolean) : Speaker {
        override val period = if (fast) 240 else 960
        override val firstPeriod = 3 * period
        override var taken = 0
        val heard = ArrayList<Int>()
        var queued = ArrayDeque<Int>()
        var startedAt: Int? = null
        var pulls = 0
        var closed = false
        var dies = false

        fun run() {
            val start = startedAt ?: return
            if (pulls == 0 && queued.size >= firstPeriod) pulls = -2 // two more at once
            while (start + pulls.toLong() * period * 1_000_000 / 48000 <= us) {
                pulls++
                repeat(minOf(period, queued.size)) { heard += queued.removeFirst(); taken++ }
            }
        }

        override fun start() { startedAt = us }
        override fun write(pcm: ByteArray, offset: Int, bytes: Int): Boolean {
            for (i in 0 until bytes / 4) queued += pcm[offset + i * 4].toInt()
            return !dies
        }
        override fun delayUs(written: Int) = ((written - taken) * 1_000_000L / 48000).toInt() + 30_000
        override fun close() { closed = true }
    }

    private fun packet(value: Int, frames: Int = 1024, late: Int = 0, margin: Int = 480): Playback.Report? {
        opened.lastOrNull()?.run()
        val pcm = ByteArray(16 + frames * 4) { if (it < 16) 99 else value.toByte() }
        return playback.play(pcm, 16, frames * 4, us - late, margin, silent = value == 0)
    }

    private fun pass(frames: Int = 1024) { us += (frames * 1_000_000L / 48000).toInt() }

    @Test
    fun steadySoundHasNoGapAndIsReportedEverySecond() {
        val reports = (0 until 470).mapNotNull { packet(1 + it % 100).also { pass() } }
        assertEquals(10, reports.size)
        assertTrue(reports.joinToString { "${it.gaps} ${it.lowest} ${it.delayUs}" }, reports.all { it.gaps == 0 && it.lowest in 480..600 && it.delayUs in 40_000..70_000 })
        val sound = opened.single().heard.dropWhile { it == 0 }
        // Every packet once and in order, with nothing in between.
        assertEquals((0 until sound.size / 1024).toList().map { 1 + it % 100 }, sound.chunked(1024).filter { it.size == 1024 }.map { it.distinct().single() })
    }

    @Test
    fun aGapStartsOverWithRoomAndWithoutTheBacklog() {
        repeat(20) { packet(1); pass() }
        us += 200_000
        // Sent meanwhile, and read all at once.
        for (late in listOf(180_000, 130_000, 80_000, 45_000)) assertNull(packet(2, late = late))
        packet(3, late = 5000)
        val s = opened.single()
        assertFalse(2 in s.queued)
        assertEquals(480 + 960 + 1024, s.queued.size)
        assertEquals(1, (0 until 60).firstNotNullOf { pass(); packet(3) }.gaps)
    }

    @Test
    fun tooMuchQueuedIsLostOnlyWhereItIsSilent() {
        repeat(4) { packet(1) }
        val s = opened.single()
        val before = s.queued.size
        packet(0)
        assertEquals(before, s.queued.size)
        packet(1)
        assertEquals(before + 1024, s.queued.size)
    }

    @Test
    fun aCallMovesToTheFastPathAtOnceAndBackInSilence() {
        packet(1); pass()
        low = true
        packet(1); pass()
        assertEquals(listOf(false, true), opened.map { it.fast })
        assertTrue(opened[0].closed)
        low = false
        packet(1); pass()
        assertEquals(2, opened.size)
        packet(0)
        assertEquals(listOf(false, true, false), opened.map { it.fast })
    }

    @Test
    fun keepsTheOldPathWithoutAFastOne() {
        packet(1); pass()
        low = true
        works = false
        repeat(3) { packet(1); pass() }
        assertFalse(opened.single().closed)
    }

    @Test
    fun opensAgainAfterAnErrorButNotAllTheTime() {
        packet(1)
        opened.single().dies = true
        packet(1)
        assertTrue(opened.single().closed)
        works = false
        packet(1)
        works = true
        us += 1_000_000
        packet(1)
        assertEquals(1, opened.size)
        us += 1_100_000
        packet(1)
        assertEquals(2, opened.size)
        assertNotNull(opened[1].startedAt)
    }

    @Test
    fun theClocksMayWrap() {
        us = Int.MAX_VALUE - 300_000
        val reports = (0 until 100).mapNotNull { packet(5).also { pass() } }
        assertEquals(2, reports.size)
        assertTrue(reports.all { it.gaps == 0 })
    }
}
