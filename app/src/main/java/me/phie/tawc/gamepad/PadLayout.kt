package me.phie.tawc.gamepad

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * The controller every slot shows Linux apps (an Xbox 360 pad as the
 * kernel's xpad driver reports it), Android's codes for its controls,
 * and the broker's wire format. `tawcroot/src/gamepad.c` holds the same
 * tables; notes/gamepads.md. No Android calls, so JVM tests can use it.
 */
internal object PadLayout {
    const val SLOTS = 4

    const val MAGIC = 0x47435754 // "TWCG"
    const val VERSION = 1
    const val OP_HELLO = 0
    const val OP_CLOCK = 1
    const val MODE_STATE = 0
    const val MODE_EVENTS = 1
    const val REQ_SIZE = 24
    const val STATE_SIZE = 128
    const val EVENT_SIZE = 24
    const val NAME_SIZE = 64

    /** Apparent size of the sparse marker files (TAWCROOT_GAMEPAD_MARKER_SIZE). */
    const val MARKER_SIZE = 0x54415743L

    const val EV_SYN = 0
    const val EV_KEY = 1
    const val EV_ABS = 3
    const val SYN_REPORT = 0
    const val SYN_DROPPED = 3

    const val CLOCK_REALTIME = 0
    const val CLOCK_MONOTONIC = 1
    const val CLOCK_BOOTTIME = 7

    private const val BUS_USB = 3
    private const val VENDOR = 0x045e
    private const val PRODUCT = 0x028e
    private const val ID_VERSION = 0x0114

    /** evdev key code of state bit i. */
    val BUTTONS = intArrayOf(0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x13a, 0x13b, 0x13c, 0x13d, 0x13e)
    const val A = 0
    const val B = 1
    const val X = 2
    const val Y = 3
    const val TL = 4
    const val TR = 5
    const val SELECT = 6
    const val START = 7
    const val MODE = 8
    const val THUMBL = 9
    const val THUMBR = 10

    /** evdev ABS code of axis i. */
    val AXES = intArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x10, 0x11)
    const val LX = 0
    const val LY = 1
    const val LT = 2
    const val RX = 3
    const val RY = 4
    const val RT = 5
    const val HAT_X = 6
    const val HAT_Y = 7

    // Android KeyEvent codes.
    const val KEY_DPAD_UP = 19
    const val KEY_DPAD_DOWN = 20
    const val KEY_DPAD_LEFT = 21
    const val KEY_DPAD_RIGHT = 22
    const val KEY_DPAD_CENTER = 23
    const val KEY_BUTTON_L2 = 104
    const val KEY_BUTTON_R2 = 105
    const val KEY_DPAD_UP_LEFT = 268
    const val KEY_DPAD_DOWN_RIGHT = 271

    /** D-pad bits as [dpadBits] returns them. */
    const val DPAD_UP = 1
    const val DPAD_DOWN = 2
    const val DPAD_LEFT = 4
    const val DPAD_RIGHT = 8

    /** A key a controller owns: Android's gamepad buttons (`BUTTON_A`
     *  .. `BUTTON_MODE`, `BUTTON_1` .. `BUTTON_16`) and the D-pad. */
    fun isPadKey(keyCode: Int): Boolean =
        keyCode in 96..110 || keyCode in 188..203 || isDpadKey(keyCode)

    fun isDpadKey(keyCode: Int): Boolean =
        keyCode in KEY_DPAD_UP..KEY_DPAD_CENTER || keyCode in KEY_DPAD_UP_LEFT..KEY_DPAD_DOWN_RIGHT

    /** State bit for an Android gamepad button, or -1 (no such control). */
    fun buttonBit(keyCode: Int): Int = when (keyCode) {
        96 -> A
        97 -> B
        99 -> X
        100 -> Y
        102 -> TL
        103 -> TR
        109 -> SELECT
        108 -> START
        110 -> MODE
        106 -> THUMBL
        107 -> THUMBR
        else -> -1
    }

    /** D-pad bits of a D-pad key (diagonals hold two), 0 for the centre. */
    fun dpadBits(keyCode: Int): Int = when (keyCode) {
        KEY_DPAD_UP -> DPAD_UP
        KEY_DPAD_DOWN -> DPAD_DOWN
        KEY_DPAD_LEFT -> DPAD_LEFT
        KEY_DPAD_RIGHT -> DPAD_RIGHT
        268 -> DPAD_UP or DPAD_LEFT
        269 -> DPAD_DOWN or DPAD_LEFT
        270 -> DPAD_UP or DPAD_RIGHT
        271 -> DPAD_DOWN or DPAD_RIGHT
        else -> 0
    }

    fun stick(v: Float): Int = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
    fun trigger(v: Float): Int = (v * 255f).roundToInt().coerceIn(0, 255)
    fun hat(v: Float): Int = if (v > 0.5f) 1 else if (v < -0.5f) -1 else 0

    /**
     * The events that turn one state into another as `(type, code,
     * value)` triples, SYN_REPORT last; empty when nothing changed.
     */
    fun diff(oldButtons: Int, oldAxes: IntArray, newButtons: Int, newAxes: IntArray): IntArray {
        val out = ArrayList<Int>()
        for (i in BUTTONS.indices) {
            val v = (newButtons shr i) and 1
            if (v != ((oldButtons shr i) and 1)) out += listOf(EV_KEY, BUTTONS[i], v)
        }
        for (i in AXES.indices) {
            if (newAxes[i] != oldAxes[i]) out += listOf(EV_ABS, AXES[i], newAxes[i])
        }
        if (out.isEmpty()) return IntArray(0)
        out += listOf(EV_SYN, SYN_REPORT, 0)
        return out.toIntArray()
    }

    /** `struct input_event` records (64-bit layout) for [events], all at [timeNs]. */
    fun encodeEvents(events: IntArray, timeNs: Long): ByteArray {
        val n = events.size / 3
        val b = ByteBuffer.allocate(n * EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val sec = timeNs / 1_000_000_000L
        val usec = timeNs % 1_000_000_000L / 1000L
        for (i in 0 until n) {
            b.putLong(sec).putLong(usec)
            b.putShort(events[3 * i].toShort()).putShort(events[3 * i + 1].toShort())
            b.putInt(events[3 * i + 2])
        }
        return b.array()
    }

    /** The STATE answer to HELLO. [present] false: no controller in the slot. */
    fun state(present: Boolean, buttons: Int, axes: IntArray, name: String): ByteArray {
        val b = ByteBuffer.allocate(STATE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(MAGIC).putInt(if (present) 0 else 1).putInt(if (present) buttons else 0)
        for (i in AXES.indices) b.putInt(if (present) axes[i] else 0)
        b.putShort(BUS_USB.toShort()).putShort(VENDOR.toShort())
        b.putShort(PRODUCT.toShort()).putShort(ID_VERSION.toShort())
        val n = if (present) cleanName(name).toByteArray(Charsets.US_ASCII) else ByteArray(0)
        b.put(n.copyOf(NAME_SIZE))
        return b.array()
    }

    /** What EVIOCGNAME shows: printable ASCII, NUL room kept. */
    fun cleanName(name: String): String =
        name.filter { it in ' '..'~' }.trim().take(NAME_SIZE - 1).ifEmpty { "TAWC Gamepad" }

    /** A 24-byte request as (magic, op, a, b), or null if it isn't one. */
    fun parseRequest(r: ByteArray): IntArray? {
        if (r.size < REQ_SIZE) return null
        val b = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
        val v = IntArray(4) { b.int }
        return if (v[0] == MAGIC) v else null
    }

    /** Linux's abstract socket name of [slot]'s broker for app uid [uid]. */
    fun socketName(uid: Int, slot: Int): String = "tawc-gamepad-$uid-$slot"
}
