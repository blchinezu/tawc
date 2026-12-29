package me.phie.tawc.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * Android side of the Linux audio bridge (notes/audio.md): plays what
 * PipeWire in the rootfs ([AudioStack]) sends and records for it, through
 * [AudioLink] and its counterpart tawc-audio, or [FifoBridge] where that
 * can't run.
 */
internal object AudioBridge {
    private const val TAG = "tawc"

    private var link: AudioLink? = null
    @Volatile private var appContext: Context? = null
    private var deviceCallback: AudioDeviceCallback? = null

    /** Linux apps are playing sound. A stream that stays silent counts for 10 s. */
    @Volatile var playing = false
        set(value) {
            if (field == value) return
            field = value
            me.phie.tawc.battery.AppPower.useChanged()
        }

    /** Moving pictures are on the screen: a video follows the clock of its
     *  sound, so that has to be exact (notes/audio.md "The film's clock"). */
    @Volatile var moving = false

    /** Idempotent. [dir] is the guest's /usr/share/tawc/audio. False: no socket there. */
    @Synchronized
    fun start(context: Context, dir: File, fifo: Boolean): Boolean {
        if (appContext != null) return true
        val app = context.applicationContext
        if (fifo) {
            FifoBridge.start(app, dir)
        } else {
            link = try {
                AudioLink(app, File(dir, "audio.sock"))
            } catch (t: Throwable) {
                Log.w(TAG, "audio: can't listen in $dir", t)
                return false
            }
        }
        appContext = app
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = applyRouting()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = applyRouting()
        }
        app.getSystemService(AudioManager::class.java)
            ?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
        deviceCallback = cb
        return true
    }

    @Synchronized
    fun stop() {
        val app = appContext ?: return
        link?.stop()
        link = null
        FifoBridge.stop()
        deviceCallback?.let { app.getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(it) }
        deviceCallback = null
        appContext = null
    }

    /** Re-apply the output/microphone picks from the settings to live streams. */
    fun applyRouting() {
        appContext?.let { AudioPorts.applyRouting(it) }
    }

    fun micPermitted(context: Context): Boolean = AudioPorts.micPermitted(context)
}
