package me.phie.tawc.compositor

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PenMouseTest {
    @Test
    fun tipAloneIsLeft() {
        assertEquals(MotionEvent.BUTTON_PRIMARY, PenMouse.tipButton(0))
    }

    @Test
    fun sideButtonIsRight() {
        assertEquals(MotionEvent.BUTTON_SECONDARY, PenMouse.tipButton(MotionEvent.BUTTON_STYLUS_PRIMARY))
        assertEquals(MotionEvent.BUTTON_SECONDARY, PenMouse.tipButton(MotionEvent.BUTTON_SECONDARY))
    }

    @Test
    fun secondButtonIsMiddle() {
        assertEquals(MotionEvent.BUTTON_TERTIARY, PenMouse.tipButton(MotionEvent.BUTTON_STYLUS_SECONDARY))
        assertEquals(MotionEvent.BUTTON_TERTIARY, PenMouse.tipButton(MotionEvent.BUTTON_TERTIARY))
    }

    @Test
    fun bothButtonsIsRight() {
        assertEquals(
            MotionEvent.BUTTON_SECONDARY,
            PenMouse.tipButton(MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY),
        )
    }

    @Test
    fun penToolsOnly() {
        assertTrue(PenMouse.isPenTool(MotionEvent.TOOL_TYPE_STYLUS))
        assertTrue(PenMouse.isPenTool(MotionEvent.TOOL_TYPE_ERASER))
        assertFalse(PenMouse.isPenTool(MotionEvent.TOOL_TYPE_FINGER))
        assertFalse(PenMouse.isPenTool(MotionEvent.TOOL_TYPE_MOUSE))
    }
}
