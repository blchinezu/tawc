package me.phie.tawc.camera

import android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
import android.hardware.camera2.CameraCharacteristics.LENS_FACING_EXTERNAL
import android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phones mount both sensors with their top edge toward the phone's right
 * side (back 90, front 270 unmirrored), so with the phone turned left
 * (right side up, 270) neither picture needs a turn, and turned right
 * (left side up, 90) both need a half turn.
 */
class UprightTurnTest {
    private fun turn(facing: Int, sensor: Int, device: Int) = PhoneCamera.uprightTurn(facing, sensor, device)

    @Test
    fun `back camera`() {
        assertEquals(90, turn(LENS_FACING_BACK, 90, 0))
        assertEquals(180, turn(LENS_FACING_BACK, 90, 90))
        assertEquals(270, turn(LENS_FACING_BACK, 90, 180))
        assertEquals(0, turn(LENS_FACING_BACK, 90, 270))
    }

    @Test
    fun `front camera`() {
        assertEquals(270, turn(LENS_FACING_FRONT, 270, 0))
        assertEquals(180, turn(LENS_FACING_FRONT, 270, 90))
        assertEquals(90, turn(LENS_FACING_FRONT, 270, 180))
        assertEquals(0, turn(LENS_FACING_FRONT, 270, 270))
    }

    @Test
    fun `external camera ignores the phone`() {
        assertEquals(0, turn(LENS_FACING_EXTERNAL, 0, 90))
    }
}
