package me.phie.tawc.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import me.phie.tawc.Settings
import me.phie.tawc.session.Capture
import java.io.File
import java.io.FileDescriptor
import kotlin.concurrent.thread

/**
 * Android side of the Linux audio bridge (notes/audio.md). PipeWire in
 * the rootfs (libpipewire-module-pipe-tunnel, [AudioStack]) writes its
 * sink to [OUT_FIFO] and reads its source from [IN_FIFO]; one thread
 * here plays the first through an [AudioTrack], another fills the second
 * from an [AudioRecord].
 *
 * Both sides open the FIFOs O_RDWR|O_NONBLOCK, so neither open blocks
 * and neither side ever sees EOF/HUP when the other restarts.
 *
 * Nothing tells us when a Linux app starts recording, but PipeWire's
 * pipe source only reads the FIFO while its node is running, i.e.
 * while something records from it. So the input thread keeps the FIFO
 * full while idle and takes "it drained" as the start, and "it stayed
 * full" as the end, opening the microphone only in between. [Capture]
 * asks for the permission then and keeps the microphone in the background.
 */
internal object AudioBridge {
    private const val TAG = "tawc"

    const val OUT_FIFO = "out.fifo"
    const val IN_FIFO = "in.fifo"

    private const val RATE = 48000
    /** s16 stereo out, s16 mono in; must match pipewire.conf. */
    private const val OUT_FRAME = 4
    private const val IN_FRAME = 2

    private const val TRACK_BUFFER_MS = 60
    /** Queued output beyond this (clock drift, a stall) is dropped
     *  down to [OUT_TARGET_MS], so latency can't build up. */
    private const val OUT_MAX_BACKLOG_MS = 120
    private const val OUT_TARGET_MS = 20
    /** No output for this long: pause the track, freeing the route. */
    private const val OUT_IDLE_PAUSE_MS = 3000L
    private const val IN_CHUNK_MS = 10
    /** The FIFO stayed full this long: nothing records any more. */
    private const val IN_STOP_AFTER_FULL_MS = 1000L

    @Volatile private var running = false
    /**
     * [stop] writes here so idle threads leave their untimed poll. One
     * pipe for the life of the process: a thread that outlived [stop]
     * never polls a closed descriptor.
     */
    private val wakePipe: Array<FileDescriptor> by lazy { Os.pipe() }
    private var threads: List<Thread> = emptyList()
    private var appContext: Context? = null
    private var deviceCallback: AudioDeviceCallback? = null

    /** Linux apps are playing sound (silence included). */
    @Volatile var playing = false
        private set(value) {
            if (field == value) return
            field = value
            me.phie.tawc.battery.AppPower.useChanged()
        }

    @Volatile private var track: AudioTrack? = null
    @Volatile private var record: AudioRecord? = null

    /** Idempotent. Creates the FIFOs in [dir] (the guest's /usr/share/tawc/audio). */
    @Synchronized
    fun start(context: Context, dir: File) {
        if (running) return
        val app = context.applicationContext
        appContext = app
        dir.mkdirs()
        val out = File(dir, OUT_FIFO)
        val inp = File(dir, IN_FIFO)
        try {
            ensureFifo(out)
            ensureFifo(inp)
        } catch (e: ErrnoException) {
            Log.w(TAG, "audio: can't create FIFOs in $dir", e)
            return
        }
        drainWake()
        running = true
        threads = listOf(
            thread(name = "tawc-audio-out", isDaemon = true) { runOutput(app, out) },
            thread(name = "tawc-audio-in", isDaemon = true) { runInput(app, inp) },
        )
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = applyRouting()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = applyRouting()
        }
        app.getSystemService(AudioManager::class.java)
            ?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
        deviceCallback = cb
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        runCatching { Os.write(wakePipe[1], byteArrayOf(0), 0, 1) }
        for (t in threads) t.join(2000)
        threads = emptyList()
        deviceCallback?.let { cb ->
            appContext?.getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(cb)
        }
        deviceCallback = null
    }

    /** Re-apply the output/microphone picks from [Settings] to live streams. */
    fun applyRouting() {
        val app = appContext ?: return
        track?.let { runCatching { it.setPreferredDevice(outputDevice(app)) } }
        record?.let { runCatching { it.setPreferredDevice(inputDevice(app)) } }
    }

    private fun outputDevice(context: Context): AudioDeviceInfo? =
        AudioDevices.resolve(AudioDevices.outputs(context), Settings.audioOutputDevice)

    private fun inputDevice(context: Context): AudioDeviceInfo? =
        AudioDevices.resolve(AudioDevices.inputs(context), Settings.audioInputDevice)

    fun micPermitted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun micAllowed(context: Context): Boolean = Settings.micEnabled && micPermitted(context)

    private fun ensureFifo(f: File) {
        try {
            if (OsConstants.S_ISFIFO(Os.lstat(f.path).st_mode)) return
            f.delete()
        } catch (_: ErrnoException) {
        }
        Os.mkfifo(f.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
    }

    private fun openFifo(f: File): FileDescriptor =
        Os.open(f.path, OsConstants.O_RDWR or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)

    /** Waits for [events] on [fd]. A [timeoutMs] of -1 waits until then or until [stop]. */
    private fun poll(fd: FileDescriptor, events: Int, timeoutMs: Int): Boolean {
        val pfd = StructPollfd().apply {
            this.fd = fd
            this.events = events.toShort()
        }
        val wake = StructPollfd().apply {
            this.fd = wakePipe[0]
            this.events = OsConstants.POLLIN.toShort()
        }
        return try {
            Os.poll(arrayOf(pfd, wake), timeoutMs) > 0 && (pfd.revents.toInt() and events) != 0
        } catch (_: ErrnoException) {
            false
        }
    }

    /** Forget the wake-up of an earlier [stop]. */
    private fun drainWake() {
        val pfd = StructPollfd().apply {
            this.fd = wakePipe[0]
            this.events = OsConstants.POLLIN.toShort()
        }
        val one = ByteArray(1)
        try {
            while (Os.poll(arrayOf(pfd), 0) > 0) Os.read(wakePipe[0], one, 0, 1)
        } catch (_: ErrnoException) {
        }
    }

    /** Non-blocking read; 0 when the FIFO is empty. */
    private fun readSome(fd: FileDescriptor, buf: ByteArray, off: Int, len: Int): Int {
        while (true) {
            try {
                return Os.read(fd, buf, off, len)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                if (e.errno == OsConstants.EAGAIN) return 0
                throw e
            }
        }
    }

    /** Non-blocking write of at most PIPE_BUF bytes, so all or nothing. */
    private fun writeAll(fd: FileDescriptor, buf: ByteArray, len: Int): Boolean {
        while (true) {
            try {
                return Os.write(fd, buf, 0, len) == len
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                if (e.errno == OsConstants.EAGAIN) return false
                throw e
            }
        }
    }

    // ---- Output: out.fifo -> AudioTrack -------------------------------

    private fun runOutput(context: Context, fifo: File) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val fd = try {
            openFifo(fifo)
        } catch (e: ErrnoException) {
            Log.w(TAG, "audio out: open failed", e)
            return
        }
        val ring = ByteRing(RATE * OUT_FRAME) // 1 s
        val readBuf = ByteArray(16 * 1024)
        val chunk = ByteArray(RATE * OUT_FRAME * 10 / 1000)
        val maxBacklog = RATE * OUT_FRAME * OUT_MAX_BACKLOG_MS / 1000
        val target = RATE * OUT_FRAME * OUT_TARGET_MS / 1000
        var tr: AudioTrack? = null
        var lastData = 0L
        var retryAt = 0L
        try {
            // Whatever PipeWire queued while nobody listened is stale.
            while (readSome(fd, readBuf, 0, readBuf.size) > 0) {}
            while (running) {
                while (true) {
                    val n = readSome(fd, readBuf, 0, readBuf.size)
                    if (n <= 0) break
                    ring.write(readBuf, n)
                }
                val now = SystemClock.uptimeMillis()
                if (ring.size < OUT_FRAME) {
                    if (playing && now - lastData > OUT_IDLE_PAUSE_MS) {
                        tr?.pause()
                        tr?.flush()
                        playing = false
                    }
                    // Paused: nothing to time, sleep until sound or stop.
                    poll(fd, OsConstants.POLLIN, if (playing) 200 else -1)
                    continue
                }
                lastData = now
                if (tr == null) {
                    if (now < retryAt) {
                        ring.clear()
                        poll(fd, OsConstants.POLLIN, 200)
                        continue
                    }
                    tr = createTrack(context)
                    if (tr == null) {
                        retryAt = now + 2000
                        continue
                    }
                    track = tr
                }
                if (!playing) {
                    tr.play()
                    playing = true
                }
                if (ring.size > maxBacklog) ring.skip(alignDown(ring.size - target, OUT_FRAME))
                val n = ring.read(chunk, alignDown(minOf(ring.size, chunk.size), OUT_FRAME))
                val w = tr.write(chunk, 0, n, AudioTrack.WRITE_BLOCKING)
                if (w < 0) {
                    Log.w(TAG, "audio out: AudioTrack.write returned $w, reopening")
                    track = null
                    tr.release()
                    tr = null
                    playing = false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio out: stopped", t)
        } finally {
            playing = false
            track = null
            tr?.release()
            runCatching { Os.close(fd) }
        }
    }

    private fun createTrack(context: Context): AudioTrack? = try {
        val min = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, RATE * OUT_FRAME * TRACK_BUFFER_MS / 1000))
            .build()
        t.setPreferredDevice(outputDevice(context))
        Log.i(TAG, "audio out: playing")
        t
    } catch (t: Throwable) {
        Log.w(TAG, "audio out: AudioTrack failed", t)
        null
    }

    // ---- Input: AudioRecord -> in.fifo --------------------------------

    private fun runInput(context: Context, fifo: File) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val fd = try {
            openFifo(fifo)
        } catch (e: ErrnoException) {
            Log.w(TAG, "audio in: open failed", e)
            return
        }
        val chunk = ByteArray(RATE * IN_FRAME * IN_CHUNK_MS / 1000)
        try {
            while (running) {
                // Idle: top the FIFO up with silence. PipeWire leaves it
                // full until something records from the source.
                @Suppress("ControlFlowWithEmptyBody")
                while (writeAll(fd, ZEROS, ZEROS.size)) {}
                if (!poll(fd, OsConstants.POLLOUT, -1)) continue
                capture(context, fd, chunk)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio in: stopped", t)
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    /** One recording session, from "PipeWire drained the FIFO" to "it stopped". */
    private fun capture(context: Context, fd: FileDescriptor, chunk: ByteArray) {
        var rec: AudioRecord? = if (micAllowed(context)) createRecord(context) else null
        Log.i(TAG, "audio in: a Linux app started recording (" +
            (if (rec != null) "microphone" else "silence: microphone off in TAWC settings or not permitted yet") + ")")
        var fullSince = 0L
        var nextSilence = SystemClock.uptimeMillis()
        // After a failed try, not while the user reads Android's question.
        var nextRecordTry = if (micAllowed(context)) nextSilence + 5000 else 0L
        var checks = 0
        Capture.begin(Capture.Kind.MICROPHONE)
        try {
            while (running) {
                // Follow the setting (and a permission grant) twice a second.
                if (++checks % 50 == 0) {
                    val allowed = micAllowed(context)
                    val now = SystemClock.uptimeMillis()
                    if (rec != null && !allowed) {
                        stopRecord(rec)
                        rec = null
                    } else if (rec == null && allowed && now >= nextRecordTry) {
                        rec = createRecord(context)
                        nextRecordTry = now + 5000
                    }
                }
                val r = rec
                if (r != null) {
                    val n = r.read(chunk, 0, chunk.size)
                    if (n <= 0) {
                        Log.w(TAG, "audio in: AudioRecord.read returned $n")
                        stopRecord(r)
                        rec = null
                        continue
                    }
                } else {
                    // Real-time paced silence keeps the source fed, and
                    // the writes still notice when recording stops.
                    nextSilence += IN_CHUNK_MS
                    val wait = nextSilence - SystemClock.uptimeMillis()
                    if (wait > 0) Thread.sleep(wait) else if (wait < -100) nextSilence = SystemClock.uptimeMillis()
                    chunk.fill(0)
                }
                if (writeAll(fd, chunk, chunk.size)) {
                    fullSince = 0L
                } else {
                    val now = SystemClock.uptimeMillis()
                    if (fullSince == 0L) {
                        fullSince = now
                    } else if (now - fullSince > IN_STOP_AFTER_FULL_MS) {
                        break
                    }
                }
            }
        } finally {
            Capture.end(Capture.Kind.MICROPHONE)
            rec?.let { stopRecord(it) }
            Log.i(TAG, "audio in: recording stopped")
        }
    }

    @SuppressLint("MissingPermission") // checked by micAllowed
    private fun createRecord(context: Context): AudioRecord? = try {
        val min = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val r = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(min, RATE * IN_FRAME / 10))
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "audio in: AudioRecord did not initialize")
            r.release()
            null
        } else {
            r.setPreferredDevice(inputDevice(context))
            r.startRecording()
            record = r
            r
        }
    } catch (t: Throwable) {
        Log.w(TAG, "audio in: AudioRecord failed", t)
        null
    }

    private fun stopRecord(r: AudioRecord) {
        if (record === r) record = null
        runCatching { r.stop() }
        r.release()
    }

    private fun alignDown(n: Int, frame: Int): Int = n - n % frame

    /** Silence for filling the idle input FIFO; PIPE_BUF so each write is atomic. */
    private val ZEROS = ByteArray(4096)

    /** Byte FIFO that drops the oldest data when full. Output thread only. */
    private class ByteRing(capacity: Int) {
        private val buf = ByteArray(capacity)
        private var head = 0
        var size = 0
            private set

        fun write(src: ByteArray, len: Int) {
            var off = 0
            var n = len
            if (n > buf.size) {
                off = n - buf.size
                n = buf.size
            }
            if (size + n > buf.size) skip(size + n - buf.size)
            var tail = (head + size) % buf.size
            var left = n
            while (left > 0) {
                val c = minOf(left, buf.size - tail)
                System.arraycopy(src, off, buf, tail, c)
                off += c
                left -= c
                tail = (tail + c) % buf.size
            }
            size += n
        }

        fun read(dst: ByteArray, len: Int): Int {
            val n = minOf(len, size)
            var left = n
            var off = 0
            while (left > 0) {
                val c = minOf(left, buf.size - head)
                System.arraycopy(buf, head, dst, off, c)
                off += c
                left -= c
                head = (head + c) % buf.size
            }
            size -= n
            return n
        }

        fun skip(len: Int) {
            val n = minOf(len, size)
            head = (head + n) % buf.size
            size -= n
        }

        fun clear() {
            head = 0
            size = 0
        }
    }
}
