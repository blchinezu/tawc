package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SshConnectionTest {
    private val direct = SshRoute("ssh me@box")
    private val throughGate = SshRoute("ssh me@box", entry = "ssh me@gate")

    private fun of(tile: SshTile, vpn: Boolean = false, secrets: SshSecrets = SshSecrets()) =
        SshConnection.of(tile, vpn, secrets, emptyList(), sshMissing = false, now = 0)

    private fun PasswordTyper.asked(connected: Boolean) = output("me@box's password: ", wholeLines = !connected, echo = false)

    @Test
    fun straightToTheMachine() {
        val c = of(SshTile(direct), secrets = SshSecrets().with(false, SshSlot.MACHINE, direct, "pw"))
        assertEquals("ssh -t -o ServerAliveInterval=30 me@box", c.command)
        assertNull(c.hop)
        assertEquals(1, c.sshs)
        assertEquals("pw", c.passwords.asked(connected = false))
    }

    @Test
    fun onlyTheVpnGoesThroughAnEntryMachine() {
        val secrets = SshSecrets().with(true, SshSlot.ENTRY, throughGate, "gate-pw").with(true, SshSlot.MACHINE, throughGate, "pw")
        val tile = SshTile(direct, vpn = throughGate)
        assertNull(of(tile, vpn = false, secrets).hop)
        val c = of(tile, vpn = true, secrets)
        assertEquals("ssh -t -o ServerAliveInterval=30 me@gate 'ssh me@box'", c.command)
        assertNotNull(c.hop)
        assertEquals(2, c.sshs)
        assertEquals("gate-pw", c.passwords.asked(connected = false))
        assertEquals("pw", c.passwords.asked(connected = true))
    }

    @Test
    fun anEntryMachineThatRefusedGetsItTyped() {
        val route = SshRoute("ssh me@box", entry = "ssh me@picky")
        assertNull(of(SshTile(route)).hop!!.output("$ ", connected = true, now = 1))
        SshConnection.typeOn(route.entry!!)
        val c = of(SshTile(route))
        assertEquals("ssh -t -o ServerAliveInterval=30 me@picky", c.command)
        assertEquals("ssh me@box", c.hop!!.output("$ ", connected = true, now = 1))
        assertEquals(1, c.sshs)
        // Others are not affected.
        assertNull(of(SshTile(throughGate)).hop!!.output("$ ", connected = true, now = 1))
        assertNull(of(SshTile(direct)).hop)
    }
}
