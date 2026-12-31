package me.phie.tawc.compositor

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import me.phie.tawc.KeyboardAndMouse

/**
 * Tracks whether Android has any mouse-class `InputDevice` attached and
 * pushes the aggregate into the compositor.
 *
 * That boolean is one of the two reasons the Wayland seat advertises
 * `wl_pointer` (the other is pointer emulation); the
 * compositor owns the capability itself. See notes/input.md.
 *
 * Touchpads count, too: they produce pointer events, not touch. So does a pen
 * where it is a mouse ([me.phie.tawc.Settings.penAsMouse], or a window's own
 * choice, [penWindow]).
 */
class MouseWatcher(context: Context) : InputManager.InputDeviceListener {
    private val inputManager = context.getSystemService(InputManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var lastReported: Boolean? = null

    fun start() {
        val im = inputManager ?: return
        im.registerInputDeviceListener(this, handler)
        active = this
        publish()
    }

    fun stop() {
        inputManager?.unregisterInputDeviceListener(this)
        if (active === this) active = null
        lastReported = null
    }

    override fun onInputDeviceAdded(deviceId: Int) = publish()

    override fun onInputDeviceRemoved(deviceId: Int) = publish()

    override fun onInputDeviceChanged(deviceId: Int) = publish()

    private fun publish() {
        val attached = anyMouseAttached()
        if (attached == lastReported) return
        lastReported = attached
        NativeBridge.nativeOnMouseAttachedChanged(attached)
    }

    private fun anyMouseAttached(): Boolean {
        val im = inputManager ?: return false
        val pen = me.phie.tawc.Settings.penAsMouse || penWindows.isNotEmpty()
        return im.inputDeviceIds.any { id ->
            val device = im.getInputDevice(id) ?: return@any false
            !device.isVirtual && (
                KeyboardAndMouse.isMouse(device.sources) ||
                    (pen && device.supportsSource(InputDevice.SOURCE_STYLUS))
                )
        }
    }

    companion object {
        private var active: MouseWatcher? = null

        private val penWindows = HashSet<String>()

        /** Whether the pen is a mouse in the window [activityId] because its program, or
         *  what is above that, says so. Main thread. */
        fun penWindow(activityId: String, asMouse: Boolean) {
            if (if (asMouse) penWindows.add(activityId) else penWindows.remove(activityId)) refresh()
        }

        /** Count again, for a changed [me.phie.tawc.Settings.penAsMouse]. Main thread. */
        fun refresh() {
            active?.publish()
        }
    }
}
