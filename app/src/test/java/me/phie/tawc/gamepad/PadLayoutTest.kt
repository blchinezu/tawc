package me.phie.tawc.gamepad

import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The broker's wire format (notes/gamepads.md, tawcroot/src/gamepad.c)
 * and Android's controls mapped onto the xpad layout.
 */
class PadLayoutTest {
    private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `android buttons map onto xpad codes`() {
        assertEquals(0x130, PadLayout.BUTTONS[PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_A)])
        assertEquals(0x133, PadLayout.BUTTONS[PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_X)])
        assertEquals(0x134, PadLayout.BUTTONS[PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_Y)])
        assertEquals(0x13a, PadLayout.BUTTONS[PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_SELECT)])
        assertEquals(0x13e, PadLayout.BUTTONS[PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_THUMBR)])
        assertEquals(-1, PadLayout.buttonBit(KeyEvent.KEYCODE_BUTTON_C))
        assertEquals(PadLayout.DPAD_UP or PadLayout.DPAD_RIGHT, PadLayout.dpadBits(KeyEvent.KEYCODE_DPAD_UP_RIGHT))
        assertTrue(PadLayout.isPadKey(KeyEvent.KEYCODE_BUTTON_16))
        assertTrue(PadLayout.isPadKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(PadLayout.isDpadKey(KeyEvent.KEYCODE_DPAD_DOWN_LEFT))
        // Back and ordinary keys stay with the keyboard path.
        assertFalse(PadLayout.isPadKey(KeyEvent.KEYCODE_BACK))
        assertFalse(PadLayout.isPadKey(KeyEvent.KEYCODE_A))
        assertFalse(PadLayout.isPadKey(KeyEvent.KEYCODE_ENTER))
    }

    @Test
    fun `axis values`() {
        assertEquals(32767, PadLayout.stick(1f))
        assertEquals(-32767, PadLayout.stick(-1f))
        assertEquals(-32768, PadLayout.stick(-2f))
        assertEquals(0, PadLayout.stick(0f))
        assertEquals(255, PadLayout.trigger(1f))
        assertEquals(0, PadLayout.trigger(-0.2f))
        assertEquals(-1, PadLayout.hat(-1f))
        assertEquals(0, PadLayout.hat(0.2f))
    }

    @Test
    fun `diff sends changes then SYN_REPORT`() {
        val zero = IntArray(8)
        assertEquals(0, PadLayout.diff(0, zero, 0, zero).size)
        val axes = IntArray(8).also { it[PadLayout.HAT_Y] = -1 }
        val ev = PadLayout.diff(0, zero, 1 shl PadLayout.B, axes)
        assertArrayEquals(intArrayOf(1, 0x131, 1, 3, 0x11, -1, 0, 0, 0), ev)
        val release = PadLayout.diff(1 shl PadLayout.B, axes, 0, axes)
        assertArrayEquals(intArrayOf(1, 0x131, 0, 0, 0, 0), release)
    }

    @Test
    fun `input_event records`() {
        val b = le(PadLayout.encodeEvents(intArrayOf(3, 0x00, -5, 0, 0, 0), 12_345_678_901L))
        assertEquals(48, b.capacity())
        assertEquals(12L, b.long)
        assertEquals(345_678L, b.long)
        assertEquals(3, b.short.toInt())
        assertEquals(0, b.short.toInt())
        assertEquals(-5, b.int)
        assertEquals(12L, b.long)
    }

    @Test
    fun `state answer`() {
        val axes = IntArray(8) { it * 10 }
        val b = le(PadLayout.state(true, 0x5, axes, "Padé \"X\""))
        assertEquals(128, b.capacity())
        assertEquals(PadLayout.MAGIC, b.int)
        assertEquals(0, b.int)
        assertEquals(5, b.int)
        for (i in 0 until 8) assertEquals(i * 10, b.int)
        assertEquals(3, b.short.toInt())
        assertEquals(0x045e, b.short.toInt())
        assertEquals(0x028e, b.short.toInt())
        assertEquals(0x0114, b.short.toInt())
        val name = ByteArray(64).also { b.get(it) }
        assertEquals("Pad \"X\"", String(name, Charsets.US_ASCII).trimEnd('\u0000'))
        val none = le(PadLayout.state(false, 0x5, axes, "x"))
        none.int
        assertEquals(1, none.int)
        assertEquals(0, none.int)
    }

    @Test
    fun `requests`() {
        val r = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(PadLayout.MAGIC).putInt(PadLayout.OP_CLOCK).putInt(1).putInt(0).array()
        assertArrayEquals(intArrayOf(PadLayout.MAGIC, 1, 1, 0), PadLayout.parseRequest(r))
        // An input_event an app wrote to the device is no request.
        assertEquals(null, PadLayout.parseRequest(PadLayout.encodeEvents(intArrayOf(17, 0, 1), 0L)))
    }

    @Test
    fun `axis map`() {
        fun device(vararg axes: Pair<Int, Float>): (Int) -> Float? = { a -> axes.toMap()[a] }
        val known = device(MotionEvent.AXIS_Z to -1f, MotionEvent.AXIS_RZ to -1f, MotionEvent.AXIS_LTRIGGER to 0f)
        assertSame(Gamepads.AxisMap.STANDARD, Gamepads.AxisMap.pick(known))
        val raw = Gamepads.AxisMap.pick(
            device(MotionEvent.AXIS_RX to -1f, MotionEvent.AXIS_RY to -1f, MotionEvent.AXIS_Z to -1f),
        )
        assertEquals(MotionEvent.AXIS_RX, raw.rightX)
        assertArrayEquals(intArrayOf(MotionEvent.AXIS_Z), raw.leftTrigger)
        assertArrayEquals(IntArray(0), raw.rightTrigger)
        assertTrue(raw.centredTriggers)
    }
}
