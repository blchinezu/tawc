package me.phie.tawc.dev

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.gamepad.Gamepads

/**
 * `gamepad`: a synthetic game controller, for device tests without a
 * real one (notes/gamepads.md "Testing"). Debug builds only.
 *
 * | `op` | Args | Does |
 * |------|------|------|
 * | `connect` | `name` | adds a controller; prints `id=<device id> slot=<n>` |
 * | `disconnect` | `id` (default: the newest) | unplugs it |
 * | `button` | `button`, `action=down|up|press`, `id` | one KeyEvent per action |
 * | `axis` | any of `x y z rz rx ry ltrigger rtrigger brake gas hat_x hat_y` (-1..1), `id` | one joystick MotionEvent; unnamed axes keep their last value |
 * | `state` | none | one line per slot (what Linux has been sent) |
 *
 * `button` is `a b x y lb rb lt rt select start mode ls rs up down left
 * right`, or `keycode=<Android key code>`. Events go through the focused
 * CompositorActivity's view, the path real controllers take, and print
 * `via=activity`; with no Linux window focused they go to [Gamepads]
 * directly (`via=direct`). `via=activity` makes a missing window an
 * error, `via=direct` skips the window.
 */
internal object GamepadActions {
    fun registerAll() {
        ActionRegistry.register("gamepad", GamepadAction)
    }

    private val BUTTONS = mapOf(
        "a" to KeyEvent.KEYCODE_BUTTON_A,
        "b" to KeyEvent.KEYCODE_BUTTON_B,
        "x" to KeyEvent.KEYCODE_BUTTON_X,
        "y" to KeyEvent.KEYCODE_BUTTON_Y,
        "lb" to KeyEvent.KEYCODE_BUTTON_L1,
        "rb" to KeyEvent.KEYCODE_BUTTON_R1,
        "lt" to KeyEvent.KEYCODE_BUTTON_L2,
        "rt" to KeyEvent.KEYCODE_BUTTON_R2,
        "select" to KeyEvent.KEYCODE_BUTTON_SELECT,
        "start" to KeyEvent.KEYCODE_BUTTON_START,
        "mode" to KeyEvent.KEYCODE_BUTTON_MODE,
        "ls" to KeyEvent.KEYCODE_BUTTON_THUMBL,
        "rs" to KeyEvent.KEYCODE_BUTTON_THUMBR,
        "up" to KeyEvent.KEYCODE_DPAD_UP,
        "down" to KeyEvent.KEYCODE_DPAD_DOWN,
        "left" to KeyEvent.KEYCODE_DPAD_LEFT,
        "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
    )

    private val AXES = mapOf(
        "x" to MotionEvent.AXIS_X,
        "y" to MotionEvent.AXIS_Y,
        "z" to MotionEvent.AXIS_Z,
        "rz" to MotionEvent.AXIS_RZ,
        "rx" to MotionEvent.AXIS_RX,
        "ry" to MotionEvent.AXIS_RY,
        "ltrigger" to MotionEvent.AXIS_LTRIGGER,
        "rtrigger" to MotionEvent.AXIS_RTRIGGER,
        "brake" to MotionEvent.AXIS_BRAKE,
        "gas" to MotionEvent.AXIS_GAS,
        "hat_x" to MotionEvent.AXIS_HAT_X,
        "hat_y" to MotionEvent.AXIS_HAT_Y,
    )

    private val lock = Any()
    private val ids = ArrayList<Int>()

    /** Each controller's axes as last sent: a MotionEvent carries them all. */
    private val axisValues = HashMap<Int, HashMap<Int, Float>>()

    private val mainHandler = Handler(Looper.getMainLooper())

    private object GamepadAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int = when (args["op"]) {
            "connect" -> connect(args, ctx)
            "disconnect" -> disconnect(args, ctx)
            "button" -> button(args, ctx)
            "axis" -> axis(args, ctx)
            "state" -> {
                ctx.out(Gamepads.describeForDev())
                0
            }
            else -> ctx.fail("gamepad: --arg op=connect|disconnect|button|axis|state required")
        }
    }

    private fun connect(args: Map<String, String>, ctx: ActionContext): Int {
        val (id, slot) = Gamepads.addVirtualForDev(args["name"] ?: "TAWC Test Pad")
        if (slot < 0) return ctx.fail("gamepad: no free slot, or the broker isn't running")
        synchronized(lock) {
            ids += id
            axisValues[id] = HashMap()
        }
        ctx.out("id=$id slot=$slot")
        return 0
    }

    private fun disconnect(args: Map<String, String>, ctx: ActionContext): Int {
        val id = deviceId(args, ctx) ?: return 2
        synchronized(lock) {
            ids.remove(id)
            axisValues.remove(id)
        }
        return if (Gamepads.removeVirtualForDev(id)) 0 else ctx.fail("gamepad: no controller $id")
    }

    private fun button(args: Map<String, String>, ctx: ActionContext): Int {
        val id = deviceId(args, ctx) ?: return 2
        val code = args["keycode"]?.toIntOrNull()
            ?: args["button"]?.let { BUTTONS[it] }
            ?: return ctx.fail("gamepad: --arg button=${BUTTONS.keys.joinToString("|")} (or keycode=N) required")
        val actions = when (args["action"] ?: "press") {
            "down" -> listOf(KeyEvent.ACTION_DOWN)
            "up" -> listOf(KeyEvent.ACTION_UP)
            "press" -> listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)
            else -> return ctx.fail("gamepad: action must be down, up or press")
        }
        val source = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_KEYBOARD
        for (action in actions) {
            val now = SystemClock.uptimeMillis()
            val event = KeyEvent(now, now, action, code, 0, 0, id, 0, 0, source)
            val status = dispatch(event, args["via"], ctx)
            if (status != 0) return status
        }
        return 0
    }

    private fun axis(args: Map<String, String>, ctx: ActionContext): Int {
        val id = deviceId(args, ctx) ?: return 2
        val values = synchronized(lock) { HashMap(axisValues[id] ?: return ctx.fail("gamepad: no controller $id")) }
        for ((name, axis) in AXES) {
            val raw = args[name] ?: continue
            val v = raw.toFloatOrNull() ?: return ctx.fail("gamepad: $name must be a number")
            values[axis] = v.coerceIn(-1f, 1f)
        }
        synchronized(lock) { axisValues[id] = values }
        val props = arrayOf(MotionEvent.PointerProperties().apply { this.id = 0 })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { for ((a, v) in values) setAxisValue(a, v) })
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_MOVE, 1, props, coords, 0, 0, 1f, 1f, id, 0,
            InputDevice.SOURCE_JOYSTICK, 0,
        )
        return try {
            dispatch(event, args["via"], ctx)
        } finally {
            event.recycle()
        }
    }

    /** `id`, else the newest synthetic controller. */
    private fun deviceId(args: Map<String, String>, ctx: ActionContext): Int? {
        args["id"]?.let {
            return it.toIntOrNull() ?: run {
                ctx.err("gamepad: id must be an integer")
                null
            }
        }
        return synchronized(lock) { ids.lastOrNull() } ?: run {
            ctx.err("gamepad: no synthetic controller (op=connect first)")
            null
        }
    }

    private fun dispatch(event: InputEvent, via: String?, ctx: ActionContext): Int {
        var handled = false
        var path = "direct"
        var missing = false
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                val activity = if (via == "direct") null else NativeBridge.serviceRefForDev()?.focusedActivity()
                when {
                    activity != null -> {
                        path = "activity"
                        handled = activity.dispatchGamepadEventForDev(event)
                    }
                    via == "activity" -> missing = true
                    event is KeyEvent -> handled = Gamepads.onKeyEvent(event)
                    event is MotionEvent -> handled = Gamepads.onMotionEvent(event)
                }
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) return ctx.fail("gamepad: main loop did not run the event within 5s")
        if (missing) return ctx.fail("gamepad: no focused CompositorActivity (no client window has focus)")
        if (!handled) return ctx.fail("gamepad: event not taken (via=$path)")
        ctx.out("via=$path")
        return 0
    }

    private fun ActionContext.fail(msg: String): Int {
        err(msg)
        return 2
    }
}
