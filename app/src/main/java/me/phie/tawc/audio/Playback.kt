package me.phie.tawc.audio

/** Where [Playback] plays: an AudioTrack, or a made-up one in tests. */
internal interface Speaker {
    /** Frames its mixer takes at once, usually. */
    val period: Int
    /** And when it starts: it fills its own buffers first. */
    val firstPeriod: Int
    /** Frames taken so far; wraps like the counter of an AudioTrack. */
    val taken: Int
    fun start()
    /** May block while its buffer is full. False: the device is gone. */
    fun write(pcm: ByteArray, offset: Int, bytes: Int): Boolean
    /** Microseconds until a frame is heard that is written now, after [written] others. */
    fun delayUs(written: Int): Int
    fun close()
}

/**
 * Plays the packets of tawc-audio (notes/audio.md "Clocks"). tawc-audio
 * keeps the two clocks together from what [play] reports; here only what
 * can't wait happens: start with some room, start over after a gap, and
 * leave out packets of silence when too much is queued. One thread.
 */
internal class Playback(
    private val open: (lowLatency: Boolean) -> Speaker?,
    private val wantsLowLatency: () -> Boolean,
    private val nowUs: () -> Int,
) {
    /** About one second of playing: the fewest frames left right before new ones came, and so on. */
    class Report(val lowest: Int, val gaps: Int, val delayUs: Int)

    private var speaker: Speaker? = null
    private var lowLatency = false
    private var written = 0
    private var retryAt: Int? = null
    /** Ran empty, and what comes in is still from before. */
    private var catchingUp = false

    private var frames = 0
    private var packets = 0
    private var lowest = Int.MAX_VALUE
    private var gaps = 0
    private var delaySum = 0L
    private var delays = 0

    /**
     * One packet, sent at [sentUs]. [margin] frames should be left when the
     * next one comes. Returns a report when one is due.
     */
    fun play(pcm: ByteArray, offset: Int, bytes: Int, sentUs: Int, margin: Int, silent: Boolean): Report? {
        val low = wantsLowLatency()
        // To the fast path at once, for a call; back when nobody hears it.
        if (speaker != null && low != lowLatency && (low || silent)) {
            open(low)?.let {
                speaker?.close()
                begin(it, margin)
            }
            lowLatency = low
        }
        val s = speaker ?: run {
            retryAt?.let { if (nowUs() - it < 0) return null }
            val opened = open(low)
            retryAt = if (opened == null) nowUs() + RETRY_US else null
            opened ?: return null
            lowLatency = low
            begin(opened, margin)
            opened
        }
        val count = bytes / AudioPorts.OUT_FRAME
        var left = written - s.taken
        if (left < 0) {
            // The counter went back: a device that started over.
            written = s.taken
            left = 0
        }
        val late = nowUs() - sentUs
        if (left == 0 && late > BACKLOG_US) {
            // Broken off already: go on with the present, not the backlog.
            catchingUp = true
            return null
        }
        if (left == 0) {
            gaps++
            catchingUp = false
            if (!silence(s, margin + s.period)) return lost()
        } else if ((silent && left > margin + s.period + SPARE_FRAMES) || late > TOO_LATE_US) {
            return null
        }
        lowest = minOf(lowest, left)
        if (packets++ % DELAY_EVERY == 0) {
            delaySum += s.delayUs(written)
            delays++
        }
        if (!s.write(pcm, offset, bytes)) return lost()
        written += count
        frames += count
        if (frames < AudioPorts.RATE) return null
        val report = Report(lowest, gaps, (delaySum / delays).toInt())
        resetReport()
        return report
    }

    fun stop() {
        speaker?.close()
        speaker = null
        catchingUp = false
    }

    private fun begin(s: Speaker, margin: Int) {
        speaker = s
        written = 0
        resetReport()
        // Started first: a write to a stopped track may come up short.
        s.start()
        silence(s, margin + s.firstPeriod)
    }

    private fun silence(s: Speaker, count: Int): Boolean {
        written += count
        return s.write(ByteArray(count * AudioPorts.OUT_FRAME), 0, count * AudioPorts.OUT_FRAME)
    }

    private fun lost(): Report? {
        stop()
        return null
    }

    private fun resetReport() {
        frames = 0
        packets = 0
        lowest = Int.MAX_VALUE
        gaps = 0
        delaySum = 0
        delays = 0
    }

    private companion object {
        const val RETRY_US = 2_000_000
        const val BACKLOG_US = 40_000
        const val TOO_LATE_US = 250_000
        const val SPARE_FRAMES = 480
        const val DELAY_EVERY = 8
    }
}
