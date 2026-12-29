package me.phie.tawc.terminal

/**
 * From the entry machine to the one behind it (notes/terminal.md "SSH
 * connections"). The command for that goes along with the first ssh. Some
 * entry machines take none that way, only at their prompt: then the
 * connection ends at once ([refused]) and the next one types it there. As
 * that leaves the entry machine's prompt behind the session, [back] tells
 * when it is over.
 * Pure; the caller looks at the terminal. In here `connected` is the tty
 * mode that ssh sets once the user is logged in.
 */
internal class EntryHop(
    /** The command that reaches the entry machine. */
    val entry: String,
    /** To be typed there; null: it went along. */
    private var line: String?,
    /** The machine behind it, where the command names one. */
    private val machine: String?,
    /** When the connection was started. */
    now: Long,
) {
    private var mayBeRefused = line == null
    private var connected = false

    /** How the connection from the entry machine ended. */
    enum class End { OVER, LOST }

    var end: End? = null
        private set

    /** The entry machine's, where [line] was typed. */
    private var prompt: String? = null

    /** Something else than [prompt] was at the cursor since. */
    private var away = false

    /** Other shells, or the user by hand, were at a prompt that looks the same. */
    private var commonPrompt = false

    /** Nothing to watch for any more. */
    val isDone: Boolean get() = line == null && prompt == null && !mayBeRefused

    /** The last sign of still being on the way to the entry machine. */
    private var onTheWayAt = now

    /** The output changed; [cursorLine] is the line with the cursor. Returns what to type now, or null. */
    fun output(cursorLine: String, connected: Boolean, now: Long): String? {
        if (!this.connected) onTheWayAt = now
        if (!connected) return null
        this.connected = true
        // The second ssh asks, so it runs.
        if (PasswordTyper.asks(cursorLine) || PasswordTyper.question(cursorLine)) reached()
        // At its prompt; what comes before it reads the keys too.
        return line?.takeIf { cursorLine.isNotBlank() }?.also { line = null; prompt = cursorLine.trim() }
    }

    /**
     * The output changed after the command was typed. The end of the session
     * once the entry machine's prompt is back below ssh's own message about
     * it; [above] are the two lines over the cursor's. After a failed login
     * there is no such message: the user reads why, at the prompt.
     */
    fun back(cursorLine: String, above: () -> List<String>): End? {
        val prompt = prompt ?: return null
        if (end != null) return null
        if (cursorLine.trim() != prompt) {
            away = true
            return null
        }
        if (!away) return null
        away = false
        val lines = above()
        val from = CLOSED.matchEntire(lines.lastOrNull().orEmpty().trim())?.groupValues?.get(1)
        // The machine's own prompt may look the same, below an ssh from there.
        if (from == null || (commonPrompt && from != machine)) {
            commonPrompt = true
            return null
        }
        end = if (lines.size > 1 && LOST in lines[lines.size - 2]) End.LOST else End.OVER
        return end
    }

    /** The machine behind it is reached, or the user took over: an end from now on is a real one. */
    fun reached() {
        mayBeRefused = false
        line = null
    }

    /** The user pressed a key; before [connected] they answer the ssh that runs here. */
    fun typed(connected: Boolean, now: Long) {
        if (connected) reached() else onTheWayAt = now
    }

    /**
     * The connection ended with [code]: whether that was the entry machine,
     * which didn't take the command. ssh's own failures have a code of their
     * own, any other is the entry machine's. Doesn't ask for [connected]: it
     * may hang up before anybody saw that.
     */
    fun refused(code: Int, now: Long): Boolean =
        // Above 128 a signal ended it, like Ctrl+C at ssh's question.
        mayBeRefused && code in 0..128 && now - onTheWayAt < AT_ONCE_MS

    private companion object {
        const val AT_ONCE_MS = 20_000L
        const val LOST = "closed by remote host"
        val CLOSED = Regex("""Connection to (\S+) closed\.""")
    }
}
