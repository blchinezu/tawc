package me.phie.tawc.install

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DistroBusyTest {
    @After fun clear() = DistroBusy.clear("a")

    @Test
    fun oneAtATimeAndSaysWhy() {
        DistroBusy.check("a")
        assertTrue(DistroBusy.mark("a", DistroBusy.BINDS))
        assertFalse(DistroBusy.mark("a", DistroBusy.EXPORT))
        val e = assertThrows(IOException::class.java) { DistroBusy.check("a") }
        assertTrue(e.message, e.message!!.contains("change its binds"))
        DistroBusy.check("b")
        DistroBusy.bypassing { DistroBusy.check("a") }
        DistroBusy.clear("a")
        DistroBusy.check("a")
        assertTrue(DistroBusy.mark("a", DistroBusy.EXPORT))
    }
}
