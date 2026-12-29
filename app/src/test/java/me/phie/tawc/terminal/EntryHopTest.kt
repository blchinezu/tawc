package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryHopTest {
    private fun sent() = EntryHop("ssh gate", null, "box", now = 0)

    @Test
    fun anEntryMachineThatEndsAtOnceRefusedTheCommand() {
        val hop = sent()
        hop.output("me@gate's password: ", connected = false, now = 1_000)
        // Typed by hand, a minute later.
        hop.typed(connected = false, now = 60_000)
        assertNull(hop.output("Only ssh is allowed", connected = true, now = 61_000))
        assertTrue(hop.refused(127, now = 61_200))
        assertTrue(hop.refused(0, now = 61_200))
        assertFalse(hop.refused(1, now = 120_000))
        // It hung up before the login was seen.
        assertTrue(sent().refused(1, now = 2_000))
    }

    @Test
    fun anEndThatIsNoRefusal() {
        // Nobody there, a wrong password, a lost connection.
        assertFalse(sent().refused(SshTile.CONNECTION_FAILED, now = 1))
        // Ctrl+C at a question of ssh's.
        assertFalse(sent().refused(130, now = 1))
        assertFalse(sent().refused(-2, now = 1))
        // The second ssh ran.
        assertFalse(sent().also { it.output("me@box's password: ", connected = true, now = 0) }.refused(1, now = 1))
        assertFalse(sent().also { it.reached() }.refused(1, now = 1))
        // The user's own exit.
        assertFalse(sent().also { it.output("me@box:~$ ", connected = true, now = 0); it.typed(connected = true, now = 1) }.refused(1, now = 2))
        // The machine's own, after a while without a key.
        assertFalse(sent().also { it.output("$ ", connected = true, now = 0); it.output("bye", connected = true, now = 300_000) }.refused(0, now = 300_001))
    }

    @Test
    fun itIsTypedOnceAtThePrompt() {
        val hop = EntryHop("ssh gate", "ssh me@box", "box", now = 0)
        assertNull(hop.output("me@gate's password: ", connected = false, now = 0))
        assertNull(hop.output("", connected = true, now = 1))
        assertEquals("ssh me@box", hop.output("$ ", connected = true, now = 2))
        assertNull(hop.output("$ ", connected = true, now = 3))
        // Never a second try.
        assertFalse(hop.refused(127, now = 4))
    }

    @Test
    fun aKeyOfTheUsersComesFirst() {
        val hop = EntryHop("ssh gate", "ssh me@box", "box", now = 0)
        hop.typed(connected = true, now = 1)
        assertNull(hop.output("$ ", connected = true, now = 2))
    }

    /** Typed at [prompt], then what the screen's end looked like, line by line. */
    private fun atPrompt(prompt: String = "> ", machine: String? = "box") =
        EntryHop("ssh gate", "ssh me@box", machine, now = 0).also { assertEquals("ssh me@box", it.output(prompt, connected = true, now = 1)) }

    private fun EntryHop.sees(vararg lines: String) = back(lines.last()) { lines.dropLast(1).takeLast(2) }

    @Test
    fun aLogoutEndsAtTheEntryMachinesPrompt() {
        val hop = atPrompt()
        assertNull(hop.sees("> "))
        assertNull(hop.sees("> ssh me@box"))
        hop.reached()
        hop.typed(connected = true, now = 2)
        assertFalse(hop.isDone)
        assertNull(hop.sees("me@box:~$ "))
        // The message is there, the prompt not yet.
        assertNull(hop.sees("logout", "Connection to box closed.", ""))
        assertEquals(EntryHop.End.OVER, hop.sees("logout", "Connection to box closed.", ">"))
        assertEquals(EntryHop.End.OVER, hop.end)
        // Told once.
        assertNull(hop.sees("Connection to box closed.", "> Killed by signal 1."))
        assertNull(hop.sees("logout", "Connection to box closed.", "> "))
    }

    @Test
    fun aLostConnectionIsNoLogout() {
        val hop = atPrompt()
        hop.sees("me@box:~$ ")
        assertEquals(EntryHop.End.LOST, hop.sees("Connection to box closed by remote host.", "Connection to box closed.", "> "))
    }

    @Test
    fun aFailedLoginStaysAtThePrompt() {
        val hop = atPrompt()
        hop.sees("> ssh me@box")
        assertNull(hop.sees("> ssh me@box", "ssh: connect to host box port 22: Connection refused", "> "))
        assertNull(hop.end)
        // By hand now, to the same machine and out of it.
        hop.sees("me@box:~$ ")
        assertEquals(EntryHop.End.OVER, hop.sees("logout", "Connection to box closed.", "> "))
    }

    @Test
    fun aPromptThatLooksTheSameElsewhere() {
        val hop = atPrompt("$ ")
        hop.sees("$ ssh me@box")
        assertNull(hop.sees("Welcome to box", "$ "))
        hop.sees("$ ssh third")
        assertNull(hop.sees("Welcome to third", "$ "))
        hop.sees("$ exit")
        // From there to a third machine and back: still on the machine.
        assertNull(hop.sees("$ exit", "Connection to third closed.", "$ "))
        hop.sees("$ exit")
        assertEquals(EntryHop.End.OVER, hop.sees("$ exit", "Connection to box closed.", "$ "))
    }

    @Test
    fun anAliasOnTheEntryMachineHasAnotherNameThere() {
        val hop = atPrompt(machine = null)
        hop.sees("me@box:~$ ")
        assertEquals(EntryHop.End.OVER, hop.sees("logout", "Connection to 10.0.0.5 closed.", "> "))
    }

    @Test
    fun nothingToWatchForWithoutTyping() {
        val hop = sent()
        assertFalse(hop.isDone)
        hop.typed(connected = true, now = 1)
        assertTrue(hop.isDone)
        assertNull(hop.sees("logout", "Connection to box closed.", "$ "))
    }
}
