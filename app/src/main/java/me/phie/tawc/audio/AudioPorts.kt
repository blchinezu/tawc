package me.phie.tawc.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import me.phie.tawc.Settings

/**
 * Opens Android's speaker and microphone in the bridge's fixed formats
 * (s16, 48 kHz, stereo out, mono in) and keeps the live ones on the
 * devices picked in [Settings].
 */
internal object AudioPorts {
    private const val TAG = "tawc"
    const val RATE = 48000
    const val OUT_FRAME = 4
    const val IN_FRAME = 2

    @Volatile private var track: AudioTrack? = null
    @Volatile private var record: AudioRecord? = null

    /**
     * A buffer of 100 ms or more makes Android take its deep buffer path,
     * which is later still.
     */
    fun openTrack(context: Context, bufferMs: Int, lowLatency: Boolean): AudioTrack? = try {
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
            .setPerformanceMode(
                if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE,
            )
            .setBufferSizeInBytes(maxOf(min, RATE * OUT_FRAME * bufferMs / 1000))
            .build()
        t.setPreferredDevice(AudioDevices.resolve(AudioDevices.outputs(context), Settings.audioOutputDevice))
        track = t
        t
    } catch (t: Throwable) {
        Log.w(TAG, "audio out: AudioTrack failed", t)
        null
    }

    fun close(t: AudioTrack) {
        if (track === t) track = null
        runCatching {
            t.pause()
            t.flush()
        }
        t.release()
    }

    @SuppressLint("MissingPermission") // checked by micAllowed
    fun openRecord(context: Context): AudioRecord? = try {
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
            r.setPreferredDevice(AudioDevices.resolve(AudioDevices.inputs(context), Settings.audioInputDevice))
            r.startRecording()
            record = r
            r
        }
    } catch (t: Throwable) {
        Log.w(TAG, "audio in: AudioRecord failed", t)
        null
    }

    fun close(r: AudioRecord) {
        if (record === r) record = null
        runCatching { r.stop() }
        r.release()
    }

    /** Re-apply the output/microphone picks from [Settings] to live streams. */
    fun applyRouting(context: Context) {
        track?.let {
            runCatching {
                it.setPreferredDevice(AudioDevices.resolve(AudioDevices.outputs(context), Settings.audioOutputDevice))
            }
        }
        record?.let {
            runCatching {
                it.setPreferredDevice(AudioDevices.resolve(AudioDevices.inputs(context), Settings.audioInputDevice))
            }
        }
    }

    fun micPermitted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun micAllowed(context: Context): Boolean = Settings.micEnabled && micPermitted(context)
}
