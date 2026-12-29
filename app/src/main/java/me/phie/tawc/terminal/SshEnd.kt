package me.phie.tawc.terminal

/**
 * What ssh says when a session is over (OpenSSH's clientloop.c). Its exit code
 * can't tell a lost connection from a logout: 255 is also what a shell there
 * may end with, or one that a signal ended, like Ctrl+C at an entry machine's
 * prompt. Pure.
 */
internal object SshEnd {
    private val CLOSED = Regex("""Connection to (\S+) closed\.\s*$""")

    /** Comes before [CLOSED], if that comes at all. */
    private val LOST = Regex("""Connection to \S+ closed by remote host|Read from remote host |^poll: """)

    /** The machine whose session [line] ends; the `^C` of a key may be in front of it. */
    fun machine(line: String): String? = CLOSED.find(line)?.groupValues?.get(1)

    fun isLost(line: String): Boolean = LOST.containsMatchIn(line)

    /**
     * Whether nothing was lost: the last [lines] of the output end with that
     * message from each ssh that ends with the connection, [count] of them.
     */
    fun isLogout(lines: List<String>, count: Int): Boolean {
        val said = lines.filter { it.isNotBlank() }.takeLast(count + 1)
        return said.size >= count && said.takeLast(count).all { machine(it) != null } && said.none(::isLost)
    }
}
