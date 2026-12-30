package me.phie.tawc

import android.view.InputDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuiScaleTest {
    private fun main(density: Int, shortSide: Int) = GuiScale.automatic(density, shortSide, external = false)
    private fun monitor(density: Int, shortSide: Int) = GuiScale.automatic(density, shortSide, external = true)

    @Test
    fun theMainScreenIsAsLargeAsAndroidsApps() {
        // The user's tablet, then as it comes from the factory.
        assertEquals(1.75f, main(272, 1536))
        assertEquals(2f, main(320, 1536))
        assertEquals(1f, main(160, 800))
    }

    @Test
    fun aPhoneKeepsRoom() {
        // The user's S23, then as it comes from the factory.
        assertEquals(2f, main(360, 1080))
        assertEquals(2f, main(450, 1080))
        assertEquals(2.5f, main(600, 1440))
        // Smaller in Android is smaller here.
        assertEquals(1.75f, main(280, 1080))
        assertEquals(1.25f, main(320, 720))
        assertEquals(0.75f, main(240, 480))
    }

    @Test
    fun aMonitorIsNeverBelowOne() {
        assertEquals(1f, monitor(125, 1080))
        assertEquals(1f, monitor(148, 1440))
        assertEquals(1.5f, monitor(223, 2160))
        assertEquals(1.25f, monitor(215, 1080))
        assertEquals(1f, monitor(160, 1080))
        assertEquals(1f, monitor(160, 480))
    }

    @Test
    fun anUnknownDisplayGetsAPlainScale() {
        assertEquals(Settings.DEFAULT_OUTPUT_SCALE, main(0, 0))
        assertEquals(1f, monitor(0, 0))
    }

    @Test
    fun theFirstChoiceCounts() {
        assertEquals(3f, GuiScale.resolve(1.75f, 3f, 2f, 1f))
        assertEquals(2f, GuiScale.resolve(1.75f, null, 2f, 1f))
        assertEquals(1.75f, GuiScale.resolve(1.75f, null, null, null))
        assertEquals(1.75f, GuiScale.resolve(1.75f, null, GuiScale.AUTOMATIC, 1f))
        // No monitor: a chosen scale is known, an automatic one isn't.
        assertEquals(2f, GuiScale.resolve(null, null, 2f))
        assertNull(GuiScale.resolve(null, GuiScale.AUTOMATIC, 2f))
    }

    @Test
    fun withKeyboardAndMouseItIsOneStepSmaller() {
        assertEquals(1.5f, GuiScale.withKeyboardAndMouse(1.75f, null, null))
        assertEquals(1.75f, GuiScale.withKeyboardAndMouse(2f))
        assertEquals(Settings.MIN_OUTPUT_SCALE, GuiScale.withKeyboardAndMouse(Settings.MIN_OUTPUT_SCALE))
    }

    @Test
    fun keyboardAndMouseCanBeChosenOrOffAtAnyLevel() {
        assertEquals(1.25f, GuiScale.withKeyboardAndMouse(1.75f, null, 1.25f))
        assertEquals(1f, GuiScale.withKeyboardAndMouse(1.75f, 1f, 1.25f))
        assertEquals(1.75f, GuiScale.withKeyboardAndMouse(1.75f, GuiScale.OFF, 1.25f))
        assertEquals(1.5f, GuiScale.withKeyboardAndMouse(1.75f, GuiScale.AUTOMATIC, 1.25f))
        assertEquals(1.75f, GuiScale.withKeyboardAndMouse(1.75f, null, GuiScale.OFF))
    }

    @Test
    fun aMouseHeldByAGameIsStillOne() {
        assertTrue(KeyboardAndMouse.isMouse(InputDevice.SOURCE_MOUSE))
        assertTrue(KeyboardAndMouse.isMouse(InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_TOUCHPAD or InputDevice.SOURCE_KEYBOARD))
        assertTrue(KeyboardAndMouse.isMouse(InputDevice.SOURCE_MOUSE_RELATIVE))
        for (other in listOf(InputDevice.SOURCE_KEYBOARD, InputDevice.SOURCE_TOUCHSCREEN, InputDevice.SOURCE_STYLUS, InputDevice.SOURCE_GAMEPAD, InputDevice.SOURCE_JOYSTICK, InputDevice.SOURCE_TRACKBALL)) {
            assertFalse(KeyboardAndMouse.isMouse(other))
        }
    }

    @Test
    fun aKeyboardThatOnlyClaimsAMouseHasNone() {
        val keys = InputDevice.SOURCE_KEYBOARD
        val mouse = InputDevice.SOURCE_MOUSE
        fun real(vararg devices: KeyboardAndMouse.Input) =
            KeyboardAndMouse.realMice(devices.filter { KeyboardAndMouse.isMouse(it.sources) }, devices.toList())

        val keyboard = KeyboardAndMouse.Input(1, keys or mouse, letters = true, external = true, model = 1 to 1)
        val realMouse = KeyboardAndMouse.Input(2, keys or mouse, letters = false, external = true, model = 2 to 2)
        assertEquals(emptySet<Int>(), real(keyboard))
        assertEquals(setOf(2), real(realMouse))
        assertEquals(setOf(2), real(keyboard, realMouse))
        // The same as two devices, as from a USB receiver.
        val keysOnly = KeyboardAndMouse.Input(3, keys, letters = true, external = true, model = 3 to 3)
        assertEquals(emptySet<Int>(), real(keysOnly, KeyboardAndMouse.Input(4, mouse, letters = false, external = true, model = 3 to 3)))
        assertEquals(setOf(4), real(keysOnly, KeyboardAndMouse.Input(4, mouse, letters = false, external = true, model = 3 to 3, proven = true)))
        // A keyboard cover's touchpad, and something built in.
        val touchpad = mouse or InputDevice.SOURCE_TOUCHPAD
        assertEquals(setOf(5), real(KeyboardAndMouse.Input(5, keys or touchpad, letters = true, external = false, model = 5 to 5)))
        assertEquals(emptySet<Int>(), real(KeyboardAndMouse.Input(6, mouse, letters = false, external = false, model = 0 to 0)))
    }

    @Test
    fun theOldDefaultBecomesAutomatic() {
        assertNull(Settings.chosenBefore(2f))
        assertEquals(1.75f, Settings.chosenBefore(1.75f))
    }
}
