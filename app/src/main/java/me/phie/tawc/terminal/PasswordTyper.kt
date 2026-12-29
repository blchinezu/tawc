package me.phie.tawc.terminal

/**
 * Types the saved passwords of an SSH tile when ssh asks for them
 * (notes/terminal.md "SSH connections"): each at most once, and none once the
 * user is logged in. Whose turn it is, the terminal's line settings tell:
 * ssh here hides what is typed while it asks, and passes every key on as
 * soon as it is connected, so whatever asks then runs on the other side.
 * Pure; the caller looks at the terminal.
 */
internal class PasswordTyper(
    /** For the ssh that runs here. */
    private var first: String?,
    /** For the one on the entry machine. */
    private var second: String?,
) {
    var done = first == null && second == null
        private set

    /**
     * The output changed; [line] is the one with the cursor. Returns the
     * password to type now, or null.
     */
    fun output(line: String, wholeLines: Boolean, echo: Boolean): String? {
        if (done) return null
        val connected = !wholeLines
        if (connected) first = null
        if (first == null && second == null) {
            done = true
            return null
        }
        if (!asks(line) || (wholeLines && echo)) return null
        return if (connected) second.also { second = null; done = true } else first.also { first = null; done = second == null }
    }

    /** The user pressed a key while [line] was the one with the cursor. */
    fun typed(line: String, wholeLines: Boolean) {
        // Before that they may answer ssh's question about a new machine, or type a password by hand.
        if (!wholeLines && !question(line) && !asks(line)) stop()
    }

    /** Logged in, or ended: whatever asks from now on isn't ssh. */
    fun stop() {
        first = null
        second = null
        done = true
    }

    companion object {
        /** `me@box's password:`, `(me@box) Password:` or just `Password:`; not `Current password:`. */
        private val ASKS = Regex("""^\s*(?:\S+'s |\(\S+\) ?)?password: *$""", RegexOption.IGNORE_CASE)

        /** `Are you sure you want to continue connecting (yes/no/[fingerprint])?`, and when it wants a yes or no. */
        private val QUESTION = Regex("""\(yes/no|'yes'""")

        fun asks(line: String): Boolean = ASKS.containsMatchIn(line)

        fun question(line: String): Boolean = QUESTION.containsMatchIn(line)
    }
}
