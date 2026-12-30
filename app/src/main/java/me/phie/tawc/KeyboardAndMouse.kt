package me.phie.tawc

import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.phie.tawc.compositor.NativeBridge

/**
 * Whether a keyboard and a mouse or touchpad are connected, both, which can
 * have a GUI scale of its own (notes/battery.md "Which GUI scale"). Watched
 * from the first question on.
 */
object KeyboardAndMouse : InputManager.InputDeviceListener {
    /** A device that connects again, or a keyboard cover turned around,
     *  is gone for a moment: programs aren't resized for that. */
    private const val GONE_MS = 1500L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val both = MutableStateFlow(false)
    private var watching = false
    /** The ids of [InputDevice]s that call themselves a mouse or touchpad. A
     *  touchpad may no longer say so while a program holds the pointer. */
    private var mice = emptySet<Int>()
    /** Those of [mice] that don't count before their pointer [moved]. */
    @Volatile private var doubtful = emptySet<Int>()
    private val gone = Runnable { set(present()) }

    val connected: StateFlow<Boolean>
        get() {
            synchronized(this) {
                val inputs = inputs()
                if (!watching && inputs != null) {
                    watching = true
                    inputs.registerInputDeviceListener(this, main)
                    both.value = present()
                }
            }
            return both
        }

    /** Android's configuration changed: maybe a keyboard cover was folded. */
    fun configurationChanged() {
        if (synchronized(this) { watching }) changed()
    }

    override fun onInputDeviceAdded(deviceId: Int) = changed()
    override fun onInputDeviceRemoved(deviceId: Int) = changed()
    override fun onInputDeviceChanged(deviceId: Int) = changed()

    /** A mouse [event] in a program's window. */
    fun moved(event: MotionEvent) {
        if (event.deviceId !in doubtful) return
        // A volume wheel may scroll without there being a pointer to move.
        if (event.getAxisValue(MotionEvent.AXIS_RELATIVE_X) == 0f && event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y) == 0f) return
        val device = inputs()?.getInputDevice(event.deviceId) ?: return
        Settings.provenMice += device.descriptor
        changed()
    }

    private fun changed() {
        main.removeCallbacks(gone)
        if (present()) set(true) else if (both.value) main.postDelayed(gone, GONE_MS)
    }

    private fun set(now: Boolean) {
        if (both.value == now) return
        both.value = now
        // Windows with a scale of their own follow [connected].
        NativeBridge.nativeSetOutputScale(Settings.outputScale)
    }

    private fun inputs(): InputManager? = Screens.context?.getSystemService(InputManager::class.java)

    @Synchronized
    private fun present(): Boolean {
        val inputs = inputs() ?: return false
        val proven = Settings.provenMice
        val devices = inputs.inputDeviceIds.toList().mapNotNull(inputs::getInputDevice).filter { !it.isVirtual && it.isEnabled }.map {
            Input(
                it.id, it.sources, it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                it.isExternal, it.vendorId to it.productId, it.descriptor in proven,
            )
        }
        val claimed = devices.filter { isMouse(it.sources) || it.id in mice }
        val real = realMice(claimed, devices)
        mice = claimed.map { it.id }.toSet()
        doubtful = mice - real
        // A cover folded back, as in CompositorActivity.physicalKeyboardConnected.
        val hidden = Screens.context?.resources?.configuration?.hardKeyboardHidden
        if (hidden == Configuration.HARDKEYBOARDHIDDEN_YES) return false
        return real.isNotEmpty() && devices.any { it.letters }
    }

    /** What counts of an [InputDevice]. [letters]: a full keyboard, not just
     *  some keys. [proven]: its pointer [moved] before. */
    internal class Input(
        val id: Int,
        val sources: Int,
        val letters: Boolean,
        val external: Boolean,
        val model: Pair<Int, Int>,
        val proven: Boolean = false,
    )

    /**
     * The ids of those [claimed] mice that are one. Many keyboards say they
     * have a mouse, in the same device or beside it, and have none. So one of
     * a keyboard, or built in, counts once its pointer has moved; a touchpad
     * that reports its fingers is always one.
     */
    internal fun realMice(claimed: List<Input>, devices: List<Input>): Set<Int> = claimed.filter { mouse ->
        mouse.proven ||
            mouse.sources and InputDevice.SOURCE_TOUCHPAD == InputDevice.SOURCE_TOUCHPAD ||
            mouse.external && devices.none { it.letters && it.model == mouse.model }
    }.map { it.id }.toSet()

    /** A mouse or touchpad, by an InputDevice's [sources]. A mouse is a
     *  relative one while a program holds the pointer, as games do. */
    fun isMouse(sources: Int): Boolean =
        listOf(InputDevice.SOURCE_MOUSE, InputDevice.SOURCE_MOUSE_RELATIVE).any { sources and it == it }
}
