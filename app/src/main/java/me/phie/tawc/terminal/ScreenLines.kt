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
        while (row >= top(emulator) && lines.size < count) {
            val (from, text) = at(emulator, row)
            lines.addFirst(text)
            row = from - 1
        }
        return lines
    }

    /** The lowest row of the screen: apt has its progress bar there, below the cursor. */
    fun last(emulator: TerminalEmulator): String = at(emulator, emulator.mRows - 1).second

    /** The line that ends in [row], and the row it starts in. */
    private fun at(emulator: TerminalEmulator, row: Int): Pair<Int, String> {
        var from = row
        while (from > top(emulator) && row - from < MAX_ROWS && goesOn(emulator, from - 1)) from--
        return from to emulator.screen.getSelectedText(0, from, emulator.mColumns, row, true).orEmpty()
    }

    /** What scrolled off a small window counts too. */
    private fun top(emulator: TerminalEmulator): Int = -emulator.screen.activeTranscriptRows

    /**
     * Whether the line in [row] goes on in the next one. The terminal keeps
     * that mark when a row is cleared and written again, so the text has to
     * reach the end too, but for a space or half of a wide character.
     */
    private fun goesOn(emulator: TerminalEmulator, row: Int): Boolean =
        emulator.screen.getLineWrap(row) &&
            emulator.screen.getSelectedText(emulator.mColumns - 2, row, emulator.mColumns, row).isNotBlank()
}
