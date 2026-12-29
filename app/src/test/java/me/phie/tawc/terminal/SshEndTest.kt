package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshEndTest {
    private fun logout(count: Int, vararg lines: String) = SshEnd.isLogout(lines.toList(), count)

    @Test
    fun ctrlCAtTheEntryMachinesPrompt() {
        assertTrue(logout(1, "logout", "Connection to 192.168.0.10 closed.", "> ^CConnection to 192.168.0.20 closed.", ""))
        // Its login to the machine failed before that.
        assertTrue(logout(1, "Permission denied, please try again.", "> ^CConnection to gate closed.", ""))
    }

    @Test
    fun straightFromTheMachine() {
        assertTrue(logout(1, "logout", "Connection to box closed.", ""))
        assertTrue(logout(1, "Connection to box closed."))
        // One that was lost there earlier doesn't count.
        assertTrue(logout(1, "Connection to third closed by remote host.", "Connection to third closed.", "me@box:~$ exit", "Connection to box closed."))
    }

    @Test
    fun aLostConnection() {
        assertFalse(logout(1, "me@box:~$ ", "Connection to box closed by remote host.", "Connection to box closed.", ""))
        assertFalse(logout(1, "me@box:~$ Read from remote host box: Connection reset by peer", "Connection to box closed.", ""))
        assertFalse(logout(1, "me@box:~$ Timeout, server box not responding.", ""))
        assertFalse(logout(1, "me@box:~$ client_loop: send disconnect: Broken pipe", ""))
        assertFalse(logout(1, "ssh: connect to host box port 22: Connection refused", ""))
        assertFalse(logout(1))
    }

    /** The command went along to the entry machine: 255 may be the second ssh's own. */
    @Test
    fun bothSayIt() {
        assertTrue(logout(2, "logout", "Connection to box closed.", "Connection to gate closed.", ""))
        assertFalse(logout(2, "ssh: connect to host box port 22: Connection refused", "Connection to gate closed.", ""))
        assertFalse(logout(2, "Connection to box closed by remote host.", "Connection to box closed.", "Connection to gate closed.", ""))
        assertFalse(logout(2, "Connection to gate closed."))
    }

    @Test
    fun theMachineItNames() {
        assertEquals("box", SshEnd.machine("Connection to box closed. "))
        assertNull(SshEnd.machine("Connection to box closed by remote host."))
    }
}
