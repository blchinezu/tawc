package me.phie.tawc.shortcuts

import android.app.Activity
import android.content.Context
import me.phie.tawc.notify.KeyTyper.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TypingRunTest {
    private class Window(val name: String) : TypeTarget {
        override val installId = "d"
        override val pid = 1
        override val usedAt = 1L
        override val isOpen = true
        override var isFocused = true
        override val activity: Activity? = null
        var refuses: Refusal? = null
        val got = ArrayList<String>()
        override fun toFront(context: Context) = Unit
        override fun key(key: Key, pressed: Boolean): Refusal? {
            if (pressed && refuses != null) return refuses
            val sym = (key as Key.Symbol).keysym
            got += (if (pressed) "+" else "-") + if (sym < 128) sym.toChar() else "ctrl"
            return null
        }
    }

    private var now = 0L
    private val zen = Window("zen")
    private val mail = Window("mail")
    private var last: Window? = zen
    private var settles = true
    private val run = TypingRun({ now }, { last }, { settles })
    private val ctrl = Key.Symbol(0xffe3)

    private fun press(c: Char): Refusal? = run.key(Key.Symbol(c.code), true).also { run.key(Key.Symbol(c.code), false); now += 25 }

    @Test
    fun staysWithTheWindow() {
        assertNull(press('a'))
        // The user looks at another one later; the sequence isn't done.
        last = mail
        now += 5_000
        assertNull(press('b'))
        assertEquals(listOf("+a", "-a", "+b", "-b"), zen.got)
        assertEquals(emptyList<String>(), mail.got)
    }

    @Test
    fun aNewSequenceIsChosenAnew() {
        press('a')
        last = mail
        now += TypingRun.PAUSE_MS + 1
        press('b')
        assertEquals(listOf("+b", "-b"), mail.got)
    }

    @Test
    fun stopsWhenTheWindowIsLeft() {
        press('a')
        zen.isFocused = false
        last = mail
        assertEquals(Refusal.NOT_IN_FRONT, press('b'))
        // Neither there nor back in the first one, however long it goes on.
        zen.isFocused = true
        repeat(100) { assertEquals(Refusal.NOT_IN_FRONT, press('c')) }
        assertEquals(listOf("+a", "-a"), zen.got)
        assertEquals(emptyList<String>(), mail.got)
        now += TypingRun.QUIET_MS
        assertNull(press('d'))
        assertEquals(listOf("+d", "-d"), mail.got)
    }

    @Test
    fun nothingStaysDown() {
        run.key(ctrl, true)
        zen.refuses = Refusal.NO_TEXT_FIELD
        assertEquals(Refusal.NO_TEXT_FIELD, run.key(Key.Symbol(0x20ac), true))
        assertEquals(listOf("+ctrl", "-ctrl"), zen.got)
        zen.refuses = null
        now += 5_000
        run.key(ctrl, true)
        run.release()
        run.release()
        assertEquals(listOf("+ctrl", "-ctrl", "+ctrl", "-ctrl"), zen.got)
    }

    @Test
    fun withoutAWindow() {
        last = null
        assertEquals(Refusal.NO_WINDOW, press('a'))
        last = zen
        settles = false
        now += 5_000
        assertEquals(Refusal.NOT_IN_FRONT, press('a'))
        assertEquals(Refusal.NOT_IN_FRONT, press('b'))
        assertEquals(emptyList<String>(), zen.got)
    }
}
