package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class RunProgressTest {
    private fun of(text: String) = RunProgress.of(text.trimIndent().lines())

    @Test
    fun apt() {
        assertEquals(RunProgress(percent = 42, at = "Progress: [ 42%] [####.....]"), of("Unpacking zen (1.2) ...\nProgress: [ 42%] [####.....]"))
        assertEquals(17, of("17% [3 firefox 12.3 MB/60 MB 20%]").percent)
    }

    @Test
    fun pacman() {
        val p = of("(1/2) installing a  [######] 100%\n(2/2) installing b  [###   ]  50%")
        assertEquals(75, p.percent)
        assertEquals(2, p.step)
        assertEquals(2, p.steps)
        assertEquals(null, of("(9/2) nonsense").percent)
    }

    @Test
    fun severalApps() {
        val p = of("==> [1/2] Firefox\nProgress: [100%]\n==> [2/2] GIMP\nProgress: [ 50%]")
        assertEquals(RunProgress(75, 2, 2, "GIMP"), p)
        // What the one before printed isn't about this one.
        assertEquals(50, of("Progress: [ 90%]\n==> [2/2] GIMP").percent)
        assertEquals(RunProgress(null, 0, 0, "Firefox"), of("==> [1/1] Firefox\nReading package lists"))
    }

    @Test
    fun saysItsLastLineOtherwise() {
        assertEquals(RunProgress(at = "Reading package lists..."), of("\u001b[1mHit:1\u001b[0m x\nReading package lists...\n\n"))
        assertEquals(RunProgress(), RunProgress.of(emptyList()))
    }
}
