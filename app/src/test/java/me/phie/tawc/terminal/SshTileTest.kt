package me.phie.tawc.terminal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshTileTest {
    private val direct = SshTile(SshRoute("ssh me@box"))

    @Test
    fun theRouteFollowsTheVpn() {
        val vpn = SshRoute("ssh box", entry = "ssh me@home")
        assertEquals(direct.direct, direct.route(onVpn = true))
        assertEquals(vpn, direct.copy(vpn = vpn).route(onVpn = true))
        assertEquals(direct.direct, direct.copy(vpn = vpn).route(onVpn = false))
    }

    @Test
    fun straightToTheMachine() {
        assertEquals("ssh -t me@box", direct.command(direct.direct, keepAlive = false))
        assertEquals("ssh -t -o ServerAliveInterval=30 me@box", direct.command(direct.direct, keepAlive = true))
        assertEquals("/usr/bin/ssh -t -p 22 me@box", SshTile(SshRoute(" /usr/bin/ssh -p 22 me@box ")).plainCommand())
        assertEquals("LANG=C ssh -t box", SshTile(SshRoute("LANG=C ssh box")).plainCommand())
        assertEquals(
            """ssh -t me@box 'printf "\033]0;tawc-ssh-login\007"; trap : INT; screen -dr; exec "${'$'}SHELL" -l'""",
            direct.copy(run = "screen -dr").plainCommand(),
        )
    }

    @Test
    fun throughAnEntryMachine() {
        val route = SshRoute("ssh me@box", entry = "ssh me@home")
        // Just as typed: it may allow nothing but ssh, and have no bash.
        assertEquals("ssh -t me@home 'ssh me@box'", SshTile(route).command(route, keepAlive = false))
        val run = SshTile(route, run = "top")
        assertTrue(run.command(route, keepAlive = false).startsWith("ssh -t me@home 'ssh -t me@box '\\''printf "))
        // An entry machine that takes no command: to its prompt, and typed there.
        assertEquals("ssh -t me@home", run.command(route, keepAlive = false, typed = true))
        assertEquals("ssh me@box", SshTile(route).onEntry(route))
        assertTrue(run.onEntry(route).startsWith("ssh -t me@box 'printf "))
        // Only the ssh here looks whether the connection is still there.
        assertEquals(1, SshTile(route).command(route, keepAlive = true).split("ServerAliveInterval").size - 1)
    }

    @Test
    fun anAliasOfTheEntryMachine() {
        val route = SshRoute("tobox", entry = "ssh me@home")
        assertEquals("ssh -t me@home 'bash -lic tobox'", SshTile(route).command(route, keepAlive = false).replace("'\\''", ""))
        // Another name for it than ssh takes its options at the end.
        assertFalse(SshTile(route).command(route, keepAlive = false).contains("tobox -t"))
        assertTrue(SshTile(route, run = "top").command(route, keepAlive = false).contains("tobox -t "))
    }

    @Test
    fun aLoginIsFilledWhereItIsEmpty() {
        val main = SshLogin("ssh me@box", "pw", saved = true)
        assertEquals(main, SshLogin("").or(main))
        assertEquals(main, SshLogin("ssh me@box ").or(main))
        // What was typed stays, and no password goes to another machine.
        assertEquals(SshLogin("ssh me@box", "mine"), SshLogin("ssh me@box", "mine").or(main))
        assertEquals(SshLogin("ssh me@box", "mine"), SshLogin("", "mine").or(main))
        assertEquals(SshLogin("ssh me@nas"), SshLogin("ssh me@nas").or(main))
        assertEquals(SshLogin("ssh me@nas"), SshLogin("ssh me@nas").or(SshLogin("")))
        assertEquals("SshLogin", main.toString())
    }

    @Test
    fun roundTrip() {
        for (t in listOf(direct, SshTile(SshRoute("ssh a"), SshRoute("ssh b", "ssh c"), "screen -dr"), SshTile(SshRoute("ssh b", "ssh c")))) {
            assertEquals(t, SshTile.fromJson(JSONObject(t.toJson().toString())))
        }
        assertNull(SshTile.fromJson(null))
        assertNull(SshTile.fromJson(JSONObject("""{"run":"x","command":" "}""")))
    }

    @Test
    fun complete() {
        assertTrue(direct.isComplete)
        assertFalse(SshTile(SshRoute("")).isComplete)
        assertFalse(SshTile(SshRoute("ssh a", entry = "")).isComplete)
        assertFalse(direct.copy(vpn = SshRoute("")).isComplete)
    }

    @Test
    fun namedAfterTheMachine() {
        fun name(command: String) = SshTile(SshRoute(command)).defaultName
        assertEquals("box", name("ssh me@box"))
        assertEquals("box", name("ssh -p 2222 -4 -i ~/.ssh/key me@box uptime"))
        assertEquals("box", name("ssh -p2222 box"))
        assertEquals("box:22", name("ssh ssh://me@box:22"))
        assertEquals("tobox", name("tobox"))
        assertEquals("ssh", name("ssh"))
    }

    @Test
    fun theUsersOwnKeepAliveStays() {
        assertTrue(SshTile.setsKeepAlive("ssh -o ServerAliveInterval=5 box", emptyList()))
        assertTrue(SshTile.setsKeepAlive("ssh box", listOf("Host *\n  serveraliveinterval 5\n")))
        assertFalse(SshTile.setsKeepAlive("ssh box", listOf("Host *\n  # ServerAliveInterval 5\n")))
    }

    @Test
    fun whatIsChosenNowhereIsTheDefault() {
        assertEquals(TerminalLook(keysBar = true, hideBars = false, keepScreenOn = false), TerminalLook.of(null, null))
        val all = TerminalChoices(keysBar = false, hideBars = true, keepOpen = true)
        assertEquals(TerminalLook(keysBar = false, hideBars = true, keepOpen = true), TerminalLook.of(null, all))
        assertEquals(TerminalLook(keysBar = true, hideBars = true), TerminalLook.of(TerminalChoices(keysBar = true, keepOpen = false), all))
        assertEquals(all, TerminalChoices.fromJson(JSONObject(all.toJson().toString())))
        assertNull(TerminalChoices.fromJson(JSONObject("{}")))
    }
}
