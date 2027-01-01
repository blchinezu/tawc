package me.phie.tawc.folders

import me.phie.tawc.install.Sh
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshSlot

/**
 * The shell command that speaks SFTP with the machine of an SSH tile, and
 * what ssh says on the way there (notes/remote-folders.md "The connection").
 * Pure.
 */
internal object FolderCommand {
    /** Comes before SFTP: the distro's profile may print something of its own. */
    const val MARK = "tawc-sftp-from-here"

    /** In the folder [of] gets: what ssh runs to ask, and the two pipes to TAWC. */
    const val PROGRAM = "askpass"
    const val QUESTIONS = "ask"
    const val ANSWERS = "answer"

    /** One question at a time: whose, a line end, the text, a NUL. The answer is a line after a `=`, or anything else for none. */
    val ASKPASS = """
        |#!/bin/sh
        |# ssh asks for something; TAWC answers.
        |cd "${'$'}TAWC_ASK" || exit 1
        |printf '%s\n%s\000' "${'$'}TAWC_ASK_FOR" "${'$'}1" > $QUESTIONS
        |IFS= read -r a < $ANSWERS || exit 1
        |case ${'$'}a in =*) printf '%s\n' "${'$'}{a#=}" ;; *) exit 1 ;; esac
        |""".trimMargin()

    private const val OPTIONS = "-o ControlMaster=no -o ClearAllForwardings=yes"
    /** Not through the entry machine: it would count the time the user takes for that one's password. */
    private const val LIMIT = " -o ConnectTimeout=15"
    private const val ALIVE = " -o ServerAliveInterval=30"

    /**
     * Null if one of the commands isn't ssh with a machine. [ask]: the
     * folder with [PROGRAM]. The entry machine only passes the connection
     * on, so it sees neither the other password nor the files.
     */
    fun of(route: SshRoute, ask: String, keepAlive: Boolean): String? {
        val machine = SshWords.parse(route.command) ?: return null
        val options = "-T -s $OPTIONS" + (if (route.entry == null) LIMIT else "") + if (keepAlive) ALIVE else ""
        val through = route.entry?.let {
            val entry = SshWords.parse(it) ?: return null
            // ssh replaces %h and %p in it, and runs it in $SHELL with `exec` in front.
            fun typed(s: String) = s.replace("%", "%%")
            " -o " + Sh.quote(
                "ProxyCommand=env TAWC_ASK_FOR=${SshSlot.ENTRY.key} ${typed(entry.start)} " +
                    "$OPTIONS$LIMIT${if (keepAlive) ALIVE else ""} -W [%h]:%p ${typed(entry.rest)}",
            )
        }.orEmpty()
        return "export TAWC_ASK=$ask TAWC_ASK_FOR=${SshSlot.MACHINE.key} SSH_ASKPASS=$ask/$PROGRAM SSH_ASKPASS_REQUIRE=force SHELL=/bin/sh; " +
            "echo $MARK; ${machine.start} $options$through ${machine.rest} sftp"
    }

    /** ssh's question whether a machine's key is the right one. */
    fun isAboutKey(prompt: String) = "(yes/no" in prompt

    private val PASSWORD = Regex("""^(?:\((\S+)\) ?|(\S+)'s )?password: *$""", RegexOption.IGNORE_CASE)

    /** Whether [prompt] is for the password of the machine [host]: it may be another one on the way there. */
    fun isForPassword(prompt: String, host: String?): Boolean {
        val m = PASSWORD.find(prompt.trim()) ?: return false
        val who = m.groupValues[1].ifEmpty { m.groupValues[2] }
        return who.isEmpty() || host == null || who.substringAfterLast('@').equals(host, ignoreCase = true)
    }

    /** [refused]: trying again won't help. */
    class Trouble(val refused: Boolean, val text: String)

    private val NOISE = listOf(
        "Warning: Permanently added", "** ", "Pseudo-terminal will not", "Permission denied, please try again", "@@@@", "debug1:",
    )
    /** What the ssh on this side says when the one to the entry machine failed. */
    private val ONLY_THAT = listOf("Connection closed by UNKNOWN", "Connection to UNKNOWN", "stdio forwarding failed", "kex_exchange_identification", "Connection reset by", "ssh_exchange_identification")
    private val REFUSED = listOf(
        "Permission denied (", "Host key verification failed", "Too many authentication failures", "subsystem request failed",
        "No such identity", "command not found", "Bad configuration option", "Cannot specify", "usage: ssh", "administratively prohibited",
    )

    /** What [stderr] says about a connection that failed. */
    fun trouble(stderr: String): Trouble {
        val lines = stderr.lines().map { it.trim() }.filter { l -> l.isNotEmpty() && NOISE.none(l::startsWith) }
        val refused = lines.any { l -> REFUSED.any { it in l } }
        if (lines.any { "REMOTE HOST IDENTIFICATION HAS CHANGED" in it }) {
            return Trouble(true, lines.lastOrNull { it.startsWith("Offending") } ?: "The machine's key has changed.")
        }
        val telling = lines.filter { l -> ONLY_THAT.none(l::startsWith) }
        return Trouble(refused, (telling.ifEmpty { lines }).lastOrNull().orEmpty())
    }
}

/** An ssh command in parts, as it was typed: [start] up to `ssh`, [rest] the options and the machine, without what runs there. */
internal class SshWords private constructor(val start: String, val rest: String, /** With the user, if it has one. */ val login: String) {
    val host: String get() = login.substringAfterLast('@')

    companion object {
        private const val WITH_VALUE = "BbcDEeFIiJLlmOoPpQRSWw"
        private val NAME = Regex("""^(?:\w+=\S*\s+)*(?:\S*/)?ssh(?=\s)""")

        fun parse(command: String): SshWords? {
            val typed = command.trim()
            val name = NAME.find(typed) ?: return null
            val at = name.range.last + 1
            var host: String? = null
            var end = at
            var value = false
            for (w in words(typed, at)) {
                val text = typed.substring(w.first, w.last + 1)
                when {
                    value -> value = false
                    text == "--" -> return null
                    text.startsWith("-") && text.length > 1 -> {
                        val i = text.drop(1).indexOfFirst { it in WITH_VALUE }
                        value = i >= 0 && i == text.length - 2
                    }
                    // Options may come after the machine too; the next word is what runs there.
                    host == null -> host = text
                    else -> break
                }
                end = w.last + 1
            }
            val login = host?.trim('"', '\'')?.removePrefix("ssh://")?.takeIf { it.substringAfterLast('@').isNotEmpty() } ?: return null
            return SshWords(typed.substring(0, at), typed.substring(at, end).trim(), login)
        }

        /** Where the shell words of [s] from [from] on are. */
        private fun words(s: String, from: Int): List<IntRange> = buildList {
            var start = -1
            var quote: Char? = null
            var i = from
            while (i < s.length) {
                val c = s[i]
                when {
                    quote != null -> if (c == quote) quote = null else if (c == '\\' && quote == '"') i++
                    c.isWhitespace() -> {
                        if (start >= 0) add(start until i)
                        start = -1
                    }
                    else -> {
                        if (start < 0) start = i
                        if (c == '"' || c == '\'') quote = c else if (c == '\\') i++
                    }
                }
                i++
            }
            if (start >= 0) add(start until s.length)
        }
    }
}
