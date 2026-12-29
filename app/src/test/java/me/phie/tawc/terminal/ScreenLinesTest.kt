package me.phie.tawc.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** With what OpenSSH and an entry machine's prompt really print, through the real terminal. */
class ScreenLinesTest {
    private fun terminal(columns: Int) = TerminalEmulator(
        object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) = Unit
            override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
            override fun onCopyTextToClipboard(text: String?) = Unit
            override fun onPasteTextFromClipboard() = Unit
            override fun onBell() = Unit
            override fun onColorsChanged() = Unit
        },
        columns, 12, 10, 20, 100, null,
    )

    private fun TerminalEmulator.prints(text: String) = text.toByteArray().let { append(it, it.size) }

    /** A program that fills the main screen, row after row, as `screen` may do. */
    private fun filled(columns: Int) = "\u001b[H\u001b[2J" + "x".repeat(columns * 12) + "\u001b[H\u001b[J[detached from 1.pts-9.box]\r\nme@box:~$ "

    private fun session(columns: Int, vararg end: String): EntryHop.End? {
        val t = terminal(columns)
        val hop = EntryHop("ssh me@gate", "ssh me@192.168.0.10", "192.168.0.10", now = 0)
        fun sees(): EntryHop.End? = hop.back(ScreenLines.atCursor(t)) { ScreenLines.above(t, 2) }
        t.prints("me@gate's password: \r\nWelcome\r\n> ")
        assertEquals("ssh me@192.168.0.10", hop.output(ScreenLines.atCursor(t), connected = true, now = 1))
        val before = listOf(
            "ssh me@192.168.0.10\r\n", "me@192.168.0.10's password: ", "\r\n",
            "Last login: Tue Dec 29\r\n\u001b[?2004h\u001b]0;me@box: ~\u0007me@box:~$ ",
            // A full-screen program, more output than fits, and the way out.
            "screen -dr\r\n\u001b[?2004l\r\u001b[?1049h\u001b[H\u001b[2J> \r\nwork\r\n", "\u001b[?1049l[detached from 1.pts-9.box]\r\n\u001b[?2004hme@box:~$ ",
            (1..40).joinToString("") { "line $it\r\n" } + "\u001b[?2004hme@box:~$ ",
            filled(columns),
        )
        for (part in before) {
            t.prints(part)
            assertNull(part, sees())
        }
        return end.map { t.prints(it); sees() }.last()
    }

    @Test
    fun aLogoutIsSeenAtAnyWidth() {
        for (columns in listOf(120, 45, 24)) {
            assertEquals("$columns columns", EntryHop.End.OVER, session(columns, "\r\n\u001b[?2004l\rlogout\r\nConnection to 192.168.0.10 closed.\r\r\n> "))
            // In pieces, as the network brings them.
            assertEquals(
                "$columns columns", EntryHop.End.OVER,
                session(columns, "\r\n\u001b[?2004l\rlogout\r\n", "Connection to 192.1", "68.0.10 closed.\r\r\n", "> "),
            )
        }
    }

    /** As the terminal ends it: its own message, below the last output. */
    @Test
    fun ctrlCAtTheEntryMachineIsALogout() {
        for (columns in listOf(120, 67, 45, 43, 36, 35, 34, 24)) {
            val t = terminal(columns)
            t.prints("me@box:~$ " + filled(columns))
            t.prints("\r\nlogout\r\nConnection to 192.168.0.10 closed.\r\r\n> ")
            t.prints("^CConnection to 192.168.0.20 closed.\r\r\n")
            t.prints("\r\n[Process completed (code 255) - press Enter]")
            assertTrue("$columns columns", SshEnd.isLogout(ScreenLines.above(t, 4), 1))
            t.prints("\r\nConnection to 192.168.0.20 closed by remote host.\r\nConnection to 192.168.0.20 closed.\r\r\n")
            t.prints("\r\n[Process completed (code 255) - press Enter]")
            assertFalse("$columns columns", SshEnd.isLogout(ScreenLines.above(t, 4), 1))
        }
    }

    @Test
    fun whatScrolledOffIsReadToo() {
        val t = terminal(40)
        t.prints((1..30).joinToString("") { "line $it\r\n" })
        assertEquals((11..30).map { "line $it" }, ScreenLines.above(t, 20))
        assertEquals(30, ScreenLines.above(t, 500).size)
    }

    @Test
    fun aLostConnectionIsSeenAtAnyWidth() {
        for (columns in listOf(120, 45, 24)) {
            assertEquals(
                "$columns columns", EntryHop.End.LOST,
                session(columns, "\r\nConnection to 192.168.0.10 closed by remote host.\r\nConnection to 192.168.0.10 closed.\r\n> "),
            )
        }
    }
}
