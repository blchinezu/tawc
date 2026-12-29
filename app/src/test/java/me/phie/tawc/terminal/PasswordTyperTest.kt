package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** As seen with OpenSSH: it asks with lines and no echo, and passes every key on once it is connected. */
class PasswordTyperTest {
    private fun PasswordTyper.here(line: String) = output(line, wholeLines = true, echo = false)
    private fun PasswordTyper.there(line: String) = output(line, wholeLines = false, echo = false)

    @Test
    fun oneMachine() {
        val t = PasswordTyper("pw", null)
        assertNull(t.output("", wholeLines = true, echo = true))
        assertEquals("pw", t.here("me@box's password: "))
        assertTrue(t.done)
        // It was wrong: the user types it.
        assertNull(t.here("me@box's password: "))
    }

    @Test
    fun aKeyLogsIn() {
        val t = PasswordTyper("pw", null)
        assertNull(t.there("me@box:~$ "))
        assertTrue(t.done)
        assertNull(t.there("Password: "))
    }

    @Test
    fun throughAnEntryMachine() {
        val t = PasswordTyper("first", "second")
        assertEquals("first", t.here("me@home's password: "))
        assertNull(t.here(""))
        assertFalse(t.done)
        assertNull(t.there("Last login: today"))
        assertEquals("second", t.there("(me@box) Password: "))
        assertTrue(t.done)
    }

    @Test
    fun theEntryMachineLetsAKeyIn() {
        val t = PasswordTyper("first", "second")
        assertEquals("second", t.there("me@box's password:"))
        assertNull(t.there("Password: "))
    }

    @Test
    fun theUserAnswersForANewMachine() {
        val t = PasswordTyper("first", "second")
        val question = "Are you sure you want to continue connecting (yes/no/[fingerprint])? "
        assertNull(t.output(question, wholeLines = true, echo = true))
        t.typed(question, wholeLines = true)
        assertEquals("first", t.here("me@home's password: "))
        assertNull(t.there(question))
        t.typed(question, wholeLines = false)
        t.typed("Please type 'yes', 'no' or the fingerprint: ", wholeLines = false)
        assertEquals("second", t.there("me@box's password: "))
    }

    @Test
    fun neverForWhatTheUserStarts() {
        val t = PasswordTyper(null, "second")
        assertNull(t.there("me@box:~$ "))
        t.typed("me@box:~$ ", wholeLines = false)
        assertTrue(t.done)
        assertNull(t.there("Password: "))
        val run = PasswordTyper(null, "second")
        run.stop()
        assertNull(run.there("Password: "))
    }

    @Test
    fun onlyWhatSshAsks() {
        for (line in listOf("me@box's password: ", "Password: ", "(me@box) Password: ", "PASSWORD:")) assertTrue(line, PasswordTyper.asks(line))
        for (line in listOf("[sudo] password for me: ", "Current password: ", "New password: ", "Enter passphrase for key '/root/.ssh/id': ", "password: x", "")) {
            assertFalse(line, PasswordTyper.asks(line))
        }
    }

    @Test
    fun notWhileItWouldBeSeen() {
        assertNull(PasswordTyper("pw", null).output("Password: ", wholeLines = true, echo = true))
    }
}
