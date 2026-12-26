package me.phie.tawc.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionServiceTest {
    private val special = 0x40000000
    private val mic = 0x80

    @Test fun aServiceThatAndroidTookDownIsNoticed() {
        assertTrue(SessionService.takenDown(37, 0, 0))
        assertTrue(SessionService.takenDown(37, mic, 0))
        assertFalse(SessionService.takenDown(37, 0, special))
        assertFalse(SessionService.takenDown(37, mic, special or mic))
    }

    @Test fun beforeAndroid14OnlyARecordingTells() {
        assertFalse(SessionService.takenDown(33, 0, 0))
        assertTrue(SessionService.takenDown(33, mic, 0))
        assertFalse(SessionService.takenDown(33, mic, mic))
    }
}
