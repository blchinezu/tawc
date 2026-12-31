package me.phie.tawc.compositor

import android.view.MotionEvent

/** The pen as a mouse ([me.phie.tawc.levels.RunChoices.penAsMouse], notes/input.md "Pen"). */
internal object PenMouse {
    /** A pen tool: its events drive the pointer while the setting is on. */
    fun isPenTool(toolType: Int): Boolean =
        toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

    /**
     * The mouse button the tip holds, from the pen buttons down as it
     * touched: the side button makes it a right click, a second one a
     * middle click. Some pens report their buttons as the mouse ones.
     */
    fun tipButton(buttonState: Int): Int = when {
        buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY) != 0 ->
            MotionEvent.BUTTON_SECONDARY
        buttonState and (MotionEvent.BUTTON_STYLUS_SECONDARY or MotionEvent.BUTTON_TERTIARY) != 0 ->
            MotionEvent.BUTTON_TERTIARY
        else -> MotionEvent.BUTTON_PRIMARY
    }
}
