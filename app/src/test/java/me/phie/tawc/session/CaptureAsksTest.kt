package me.phie.tawc.session

import me.phie.tawc.session.Capture.Kind
import me.phie.tawc.session.Capture.Kind.CAMERA
import me.phie.tawc.session.Capture.Kind.MICROPHONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureAsksTest {
    private val asks = CaptureAsks()
    /** Android's side: granted permissions, and refusals so far. */
    private val granted = HashSet<Kind>()
    private val refusals = HashMap<Kind, Int>()

    /** shouldShowRequestPermissionRationale: only between the first refusal and the last. */
    private fun denied(k: Kind) = k !in granted && refusals[k] == 1
    private fun next(vararg wanted: Kind) = asks.next(wanted.filter { it !in granted }, ::denied)
    private fun answered() = asks.answered({ it in granted }, ::denied)
    private fun refuse(k: Kind) { refusals.merge(k, 1, Int::plus) }

    @Test
    fun aCallAsksForOneThenTheOther() {
        asks.began(MICROPHONE)
        asks.began(CAMERA)
        assertEquals(MICROPHONE, next(MICROPHONE, CAMERA))
        assertNull(next(MICROPHONE, CAMERA))
        granted += MICROPHONE
        assertNull(answered())
        assertEquals(CAMERA, next(MICROPHONE, CAMERA))
        granted += CAMERA
        assertNull(answered())
        assertNull(next(MICROPHONE, CAMERA))
    }

    @Test
    fun oneQuestionPerRecording() {
        asks.began(MICROPHONE)
        assertEquals(MICROPHONE, next(MICROPHONE))
        refuse(MICROPHONE)
        assertNull(answered())
        assertNull(next(MICROPHONE))
        asks.began(MICROPHONE)
        assertEquals(MICROPHONE, next(MICROPHONE))
    }

    @Test
    fun theLastRefusalTurnsItOff() {
        asks.began(CAMERA)
        next(CAMERA)
        refuse(CAMERA)
        assertNull(answered())
        asks.began(CAMERA)
        next(CAMERA)
        refuse(CAMERA)
        assertEquals(CAMERA, answered())
        assertNull(answered())
    }

    @Test
    fun closingTheQuestionIsNoRefusal() {
        for (before in 0..1) {
            refusals[MICROPHONE] = before
            asks.began(MICROPHONE)
            assertEquals(MICROPHONE, next(MICROPHONE))
            assertNull(answered())
        }
    }

    @Test
    fun aRestartedStreamDoesNotAskOverTheOpenQuestion() {
        asks.began(CAMERA)
        assertEquals(CAMERA, next(CAMERA))
        asks.began(CAMERA)
        assertNull(next(CAMERA))
        answered()
        assertNull(next(CAMERA))
    }
}
