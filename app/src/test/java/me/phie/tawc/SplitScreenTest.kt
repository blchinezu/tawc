package me.phie.tawc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which windows count as a half of a split screen ([SplitScreen.isHalf]). */
class SplitScreenTest {

    /** The end of a `Configuration.toString()`, with the Lenovo tablet's sizes. */
    private fun configuration(bounds: String, mode: String) =
        "sw800dp winConfig={ mBounds=Rect($bounds) mAppBounds=Rect($bounds) mMaxBounds=Rect(0, 0 - 2560, 1536) " +
            "mDisplayRotation=ROTATION_90 mWindowingMode=$mode mDisplayWindowingMode=fullscreen mActivityType=standard " +
            "mAlwaysOnTop=undefined mRotation=ROTATION_90} s.12}"

    @Test
    fun aHalfAboveATaskbar() {
        assertTrue(SplitScreen.isHalf(configuration("1287, 0 - 2560, 1480", "multi-window")))
    }

    @Test
    fun aWholeOrFloatingWindowIsNone() {
        assertFalse(SplitScreen.isHalf(configuration("0, 0 - 2560, 1536", "fullscreen")))
        assertFalse(SplitScreen.isHalf(configuration("300, 200 - 1500, 1100", "freeform")))
    }
}
