package me.phie.tawc.audio

import android.content.Context
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import me.phie.tawc.session.Capture
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread

/**
 * The app's end of tawc-audio (audiobridge/, notes/audio.md): a socket
 * in the shared folder with one connection for the speaker and one for
 * the microphone, a thread each. Both sleep in a read while there is
 * nothing to do. Messages: audiobridge/protocol.h.
 */
internal class AudioLink(private val context: Context, private val file: File) {
    private val bound = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
    private val server: LocalServerSocket
    private val connections = Collections.synchronizedSet(HashSet<LocalSocket>())
    private val threads = Collections.synchronizedSet(HashSet<Thread>())
    @Volatile private var stopped = false

    /** When the last recording ended, [RECORDING] during one. */
    @Volatile private var recordedAt = 0L

    init {
        file.delete()
        bound.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        server = LocalServerSocket(bound.fileDescriptor)
        start("tawc-audio-accept", ::accept)
    }

    fun stop() {
        stopped = true
        // close() alone doesn't wake a blocked accept() or read().
        runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
        synchronized(connections) { connections.forEach(::hangUp) }
        for (t in synchronized(threads) { threads.toList() }) t.join(2000)
        runCatching { server.close() }
        runCatching { bound.close() }
        file.delete()
    }

    private fun start(name: String, body: () -> Unit) {
        threads += thread(name = name, isDaemon = true) {
            try {
                body()
            } catch (t: Throwable) {
                Log.w(TAG, "audio: $name stopped", t)
            } finally {
                threads -= Thread.currentThread()
            }
        }
    }

    private fun hangUp(s: LocalSocket) {
        runCatching { Os.shutdown(s.fileDescriptor, OsConstants.SHUT_RDWR) }
    }

    private fun accept() {
        while (!stopped) {
            val s = try {
                server.accept()
            } catch (e: IOException) {
                if (!stopped) Log.w(TAG, "audio: accept failed", e)
                return
            }
            connections += s
            // stop() may have gone through the list already.
            if (stopped) hangUp(s)
            val c = Connection(s)
            c.timeoutMs = HELLO_MS
            val hello = c.read() >= HEADER && c.op == HELLO && c.a == MAGIC && c.b == VERSION &&
                s.peerCredentials.uid == Process.myUid()
            if (!hello) {
                close(s)
                continue
            }
            c.timeoutMs = 0
            val speaker = c.c == 0
            start(if (speaker) "tawc-audio-out" else "tawc-audio-in") {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                try {
                    if (speaker) serveSpeaker(c) else serveMicrophone(c)
                } finally {
                    // Without its other half tawc-audio starts over.
                    close(s)
                }
            }
        }
    }

    private fun close(s: LocalSocket) {
        connections -= s
        hangUp(s)
        runCatching { s.close() }
    }

    /** One end of a connection and its packet buffer: a header, then PCM. */
    private class Connection(private val socket: LocalSocket) {
        val bytes = ByteArray(HEADER + MAX_FRAMES * AudioPorts.OUT_FRAME)
        private val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private val answer = ByteArray(HEADER)
        private val pfd = StructPollfd().apply { fd = socket.fileDescriptor }
        private val pfds = arrayOf(pfd)

        val op get() = view.getInt(0)
        val a get() = view.getInt(4)
        val b get() = view.getInt(8)
        val c get() = view.getInt(12)

        /** [read] gives up after this long; 0 never. */
        var timeoutMs = 0
            set(value) {
                if (field == value) return
                field = value
                socket.soTimeout = value
            }

        /** The size of the next packet, 0 at the end, [TIMEOUT]. */
        fun read(): Int {
            while (true) {
                try {
                    return Os.read(socket.fileDescriptor, bytes, 0, bytes.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN) return TIMEOUT
                    if (e.errno != OsConstants.EINTR) return 0
                }
            }
        }

        /** Something to read, the end included, within [timeoutMs]. */
        fun hasNews(timeoutMs: Int): Boolean = poll(OsConstants.POLLIN, timeoutMs)

        /** A header, with the PCM behind it in [bytes]. Dropped if tawc-audio doesn't read. */
        fun writePcm(op: Int, a: Int, b: Int, pcmBytes: Int) {
            view.putInt(0, op).putInt(4, a).putInt(8, b).putInt(12, 0)
            if (poll(OsConstants.POLLOUT, 0)) write(bytes, HEADER + pcmBytes)
        }

        fun writeMessage(op: Int, a: Int, b: Int, c: Int) {
            ByteBuffer.wrap(answer).order(ByteOrder.LITTLE_ENDIAN).putInt(op).putInt(a).putInt(b).putInt(c)
            if (poll(OsConstants.POLLOUT, 0)) write(answer, answer.size)
        }

        /** A failure shows in the next [read]. */
        private fun write(buf: ByteArray, size: Int) {
            runCatching { Os.write(socket.fileDescriptor, buf, 0, size) }
        }

        private fun poll(events: Int, timeoutMs: Int): Boolean {
            pfd.events = events.toShort()
            pfd.revents = 0
            return try {
                Os.poll(pfds, timeoutMs) > 0
            } catch (_: ErrnoException) {
                false
            }
        }
    }

    // ---- Speaker ------------------------------------------------------

    private fun serveSpeaker(c: Connection) {
        val playback = Playback(
            open = { lowLatency -> TrackSpeaker.open(context, lowLatency) },
            wantsLowLatency = { recordedAt.let { it == RECORDING || it != 0L && SystemClock.uptimeMillis() - it < LINGER_MS } },
            nowUs = ::nowUs,
        )
        var moving = false
        // What was played since pictures moved.
        var stillBytes = 0
        fun pause() {
            playback.stop()
            c.timeoutMs = 0
            AudioBridge.playing = false
        }
        try {
            while (true) {
                val n = c.read()
                if (n == TIMEOUT) {
                    pause()
                    continue
                }
                if (n < HEADER) return
                when (c.op) {
                    PLAY -> {
                        AudioBridge.playing = true
                        c.timeoutMs = IDLE_PAUSE_MS
                        playback.play(c.bytes, HEADER, n - HEADER, sentUs = c.a, margin = c.b, silent = c.c != 0)
                            ?.let { c.writeMessage(LEVEL, it.lowest, it.gaps, it.delayUs) }
                        stillBytes = if (AudioBridge.moving) 0 else (stillBytes + n - HEADER).coerceAtMost(STILL_BYTES)
                        if (if (moving) stillBytes == STILL_BYTES else AudioBridge.moving) {
                            moving = !moving
                            c.writeMessage(CYCLE, if (moving) MOVING_CYCLE else 0, 0, 0)
                        }
                    }
                    SILENT -> pause()
                }
            }
        } finally {
            playback.stop()
            AudioBridge.playing = false
        }
    }

    private class TrackSpeaker private constructor(private val track: AudioTrack) : Speaker {
        private val stamp = AudioTimestamp()
        private val fast = track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        override val period = AudioPorts.RATE / 1000 * if (fast) 5 else 20
        override val firstPeriod = AudioPorts.RATE / 1000 * if (fast) 10 else 50
        override val taken get() = track.playbackHeadPosition

        override fun start() = track.play()

        override fun write(pcm: ByteArray, offset: Int, bytes: Int): Boolean {
            val n = track.write(pcm, offset, bytes, AudioTrack.WRITE_BLOCKING)
            if (n < 0) Log.w(TAG, "audio out: AudioTrack.write returned $n, reopening")
            return n >= 0
        }

        override fun delayUs(written: Int): Int {
            if (track.getTimestamp(stamp) && stamp.framePosition > 0) {
                val queued = (written - stamp.framePosition.toInt()).toLong() * 1_000_000 / AudioPorts.RATE
                val delay = queued - (System.nanoTime() - stamp.nanoTime) / 1000
                if (delay in 1..MAX_DELAY_US) return delay.toInt()
            }
            // Not known right after the start.
            return ((written - taken) * 1000L / (AudioPorts.RATE / 1000)).toInt() + if (fast) 15_000 else 45_000
        }

        override fun close() = AudioPorts.close(track)

        companion object {
            fun open(context: Context, lowLatency: Boolean): Speaker? =
                AudioPorts.openTrack(context, BUFFER_MS, lowLatency)?.let {
                    // By default a track waits for a full buffer.
                    if (android.os.Build.VERSION.SDK_INT >= 31) runCatching { it.setStartThresholdInFrames(1) }
                    TrackSpeaker(it)
                }
        }
    }

    // ---- Microphone ---------------------------------------------------

    private fun serveMicrophone(c: Connection) {
        while (true) {
            if (c.read() < HEADER) return
            if (c.op == RECORD && !capture(c)) return
        }
    }

    /**
     * One recording, until tawc-audio ends it. Programs that open the
     * microphone again right after (Easy Effects, a call that starts) keep
     * the open one. False: the connection is gone.
     */
    private fun capture(c: Connection): Boolean {
        var number = c.a
        var rec: AudioRecord? = null
        var time = CaptureClock()
        var checkAt = 0L
        var retryAt = 0L
        Capture.begin(Capture.Kind.MICROPHONE)
        recordedAt = RECORDING
        try {
            while (true) {
                // Follow the setting (and a permission grant) twice a second.
                val now = SystemClock.uptimeMillis()
                if (now >= checkAt) {
                    checkAt = now + CHECK_MS
                    val allowed = AudioPorts.micAllowed(context)
                    if (rec != null && !allowed) {
                        AudioPorts.close(rec)
                        rec = null
                    } else if (rec == null && allowed && now >= retryAt) {
                        rec = AudioPorts.openRecord(context)
                        time = CaptureClock()
                        if (rec == null) retryAt = now + RETRY_MS
                    }
                }
                val r = rec
                if (r != null) {
                    // A short wait, then all there is: devices deliver 4 to 20 ms at a time.
                    var n = r.read(c.bytes, HEADER, MIC_CHUNK, AudioRecord.READ_BLOCKING)
                    if (n > 0) {
                        n += r.read(c.bytes, HEADER + n, MIC_MAX - n, AudioRecord.READ_NON_BLOCKING).coerceAtLeast(0)
                        val at = time.lastFrameUs(r, n / AudioPorts.IN_FRAME)
                        c.writePcm(CAPTURED, number, at, n)
                    } else {
                        Log.w(TAG, "audio in: AudioRecord.read returned $n")
                        AudioPorts.close(r)
                        rec = null
                    }
                }
                // Without a microphone tawc-audio has silence of its own.
                while (c.hasNews(if (rec != null) 0 else CHECK_MS.toInt())) {
                    if (c.read() < HEADER) return false
                    if (c.op != END) continue
                    if (!c.hasNews(REOPEN_MS)) return true
                    if (c.read() < HEADER) return false
                    number = c.a
                    rec?.let { time.skipOld(it, c.bytes) }
                }
            }
        } finally {
            rec?.let { AudioPorts.close(it) }
            recordedAt = SystemClock.uptimeMillis()
            Capture.end(Capture.Kind.MICROPHONE)
        }
    }

    /** When the last frame read was recorded, by Android's own account. */
    private class CaptureClock {
        private val stamp = AudioTimestamp()
        private var valid = false
        private var frames = 0L
        private var reads = 0

        /** Leave out what was recorded while nobody listened. */
        fun skipOld(r: AudioRecord, into: ByteArray) {
            while (true) {
                val n = r.read(into, 0, into.size, AudioRecord.READ_NON_BLOCKING)
                if (n <= 0) return
                frames += n / AudioPorts.IN_FRAME
            }
        }

        fun lastFrameUs(r: AudioRecord, count: Int): Int {
            frames += count
            if (reads++ % STAMP_EVERY == 0) {
                valid = r.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            }
            val now = System.nanoTime()
            if (valid) {
                val at = stamp.nanoTime + (frames - stamp.framePosition) * 1_000_000_000 / AudioPorts.RATE
                if (now - at in 0..MAX_AGE_NS) return (at / 1000).toInt()
            }
            return ((now - USUAL_AGE_NS) / 1000).toInt()
        }

        private companion object {
            const val STAMP_EVERY = 32
            const val MAX_AGE_NS = 200_000_000L
            const val USUAL_AGE_NS = 10_000_000L
        }
    }

    private companion object {
        const val TAG = "tawc"

        // audiobridge/protocol.h
        const val MAGIC = 0x55415754
        const val VERSION = 1
        const val HEADER = 16
        const val MAX_FRAMES = 2048
        const val HELLO = 1
        const val PLAY = 2
        const val SILENT = 3
        const val LEVEL = 4
        const val RECORD = 5
        const val END = 6
        const val CAPTURED = 7
        const val CYCLE = 8

        /** In frames, 11 ms. */
        const val MOVING_CYCLE = 512
        /** A minute: a change of the cycle makes the film's clock jump, so not at each pause. */
        const val STILL_BYTES = 60 * AudioPorts.RATE * AudioPorts.OUT_FRAME

        const val TIMEOUT = -1
        const val HELLO_MS = 2000
        const val BUFFER_MS = 90
        const val MAX_DELAY_US = 2_000_000L
        /** Nothing came for this long: pause the track, freeing the route. */
        const val IDLE_PAUSE_MS = 3000
        /** The fast path stays this long after a recording. */
        const val LINGER_MS = 10_000L
        const val RECORDING = Long.MAX_VALUE
        const val CHECK_MS = 500L
        const val REOPEN_MS = 300
        const val RETRY_MS = 5000L
        const val MIC_CHUNK = AudioPorts.RATE * AudioPorts.IN_FRAME / 100
        const val MIC_MAX = MAX_FRAMES * AudioPorts.IN_FRAME

        /** CLOCK_MONOTONIC in us, like tawc-audio's. */
        fun nowUs(): Int = (System.nanoTime() / 1000).toInt()
    }
}
