package me.phie.tawc.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
