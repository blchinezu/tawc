package me.phie.tawc.terminal

import com.termux.terminal.TerminalEmulator

/** Lines as a program wrote them, joined from the rows they were wrapped into. */
internal object ScreenLines {
    /** A line may go over this many rows. */
    private const val MAX_ROWS = 5

    /** The line with the cursor. */
    fun atCursor(emulator: TerminalEmulator): String = at(emulator, emulator.cursorRow).second

    /** Up to [count] lines over that one, from the top. */
    fun above(emulator: TerminalEmulator, count: Int): List<String> {
        val lines = ArrayDeque<String>()
        var row = at(emulator, emulator.cursorRow).first - 1
        while (row >= 0 && lines.size < count) {
            val (from, text) = at(emulator, row)
            lines.addFirst(text)
            row = from - 1
        }
        return lines
    }

    /** The line that ends in [row], and the row it starts in. */
    private fun at(emulator: TerminalEmulator, row: Int): Pair<Int, String> {
        var from = row
        while (from > 0 && row - from < MAX_ROWS && emulator.screen.getLineWrap(from - 1)) from--
        return from to emulator.screen.getSelectedText(0, from, emulator.mColumns, row, true).orEmpty()
    }
}
