package me.phie.tawc.terminal

import me.phie.tawc.install.Sh
import org.json.JSONObject

/**
 * One way to a machine: [command] reaches it, from this device or, with
 * [entry], from the machine that [entry] reaches. Both as the user would type
 * them (`ssh me@box`).
 */
data class SshRoute(val command: String, val entry: String? = null) {
    val isComplete: Boolean get() = command.isNotBlank() && entry?.isBlank() != true

    val slots: List<SshSlot> get() = if (entry != null) listOf(SshSlot.ENTRY, SshSlot.MACHINE) else listOf(SshSlot.MACHINE)

    /** What a password of [slot] was given for: with another way to the machine it isn't typed. */
    fun way(slot: SshSlot): String =
        if (slot == SshSlot.ENTRY) entry.orEmpty().trim() else listOfNotNull(entry, command).joinToString("\n") { it.trim() }
}

/** One machine in the tile editor: its ssh command and the password for it. [saved]: it came from the store and isn't shown. */
data class SshLogin(val command: String, val password: String = "", val saved: Boolean = false) {
    /** With what is empty here from [other]; its password only for the same command. */
    fun or(other: SshLogin): SshLogin = when {
        other.command.isBlank() || (command.isNotBlank() && command.trim() != other.command.trim()) -> this
        password.isNotEmpty() -> copy(command = other.command)
        else -> other
    }

    /** Not for logs. */
    override fun toString() = "SshLogin"
}

/** Whose password it is. */
enum class SshSlot(val key: String) { MACHINE("machine"), ENTRY("entry") }

/**
 * An SSH connection as a tile ([me.phie.tawc.launcher.EntryFields.ssh], notes/terminal.md
 * "SSH connections"). The passwords are not in here ([SshPasswords]).
 */
data class SshTile(
    val direct: SshRoute,
    /** Used instead while the distro is on a VPN; null: [direct] always. */
    val vpn: SshRoute? = null,
    /** Runs on the machine after the login. */
    val run: String? = null,
) {
    val isComplete: Boolean get() = direct.isComplete && vpn?.isComplete != false

    fun route(onVpn: Boolean): SshRoute = vpn?.takeIf { onVpn } ?: direct

    val hasEntry: Boolean get() = direct.entry != null || vpn?.entry != null

    /** Its entry machine, the one for the VPN before the other; null without one. */
    fun entryMachine(secrets: SshSecrets): SshLogin? {
        val route = vpn?.takeIf { it.entry != null } ?: direct
        val password = secrets.get(vpn = route !== direct, SshSlot.ENTRY, route).orEmpty()
        return route.entry?.let { SshLogin(it, password, saved = password.isNotEmpty()) }
    }

    private val last: String? get() = run?.trim()?.ifEmpty { null }?.let(::afterLogin)

    /**
     * The shell command for [route]; [keepAlive]: ssh notices by itself when
     * the connection is gone. [typed]: only to the entry machine, where
     * [onEntry] is typed ([EntryHop]).
     */
    fun command(route: SshRoute, keepAlive: Boolean, typed: Boolean = false): String {
        if (route.entry == null) return ssh(route.command, keepAlive, last)
        if (typed) return ssh(route.entry, keepAlive, null)
        val there = onEntry(route)
        // An entry machine may have no bash and allow nothing but ssh. An alias needs an interactive shell.
        return ssh(route.entry, keepAlive, if (SSH.containsMatchIn(route.command)) there else "bash -lic " + Sh.quote(there))
    }

    /** What runs on the entry machine: as the user typed it, but for "Then run". */
    fun onEntry(route: SshRoute): String = last?.let { ssh(route.command, keepAlive = false, it) } ?: route.command.trim()

    /** What the tile is called without a name of its own. */
    val defaultName: String get() = hostIn(direct.command) ?: direct.command.trim()

    /** What a TAWC from before these tiles runs. */
    fun plainCommand(): String = command(direct, keepAlive = false)

    fun toJson(): JSONObject = JSONObject().apply {
        put(direct)
        vpn?.let { put("vpn", JSONObject().apply { put(it) }) }
        run?.let { put("run", it) }
    }

    companion object {
        /** The title a login sets, which no prompt has asked for yet. */
        const val LOGGED_IN = "tawc-ssh-login"

        private const val ALIVE = "-o ServerAliveInterval=30"

        /** Up to the program's name; `ssh` may have a path and variables in front. */
        private val SSH = Regex("""^\s*(?:\w+=\S*\s+)*(?:\S*/)?ssh(?=\s|$)""")

        fun fromJson(o: JSONObject?): SshTile? {
            if (o == null) return null
            return SshTile(route(o) ?: return null, o.optJSONObject("vpn")?.let(::route), text(o, "run"))
        }

        private fun route(o: JSONObject): SshRoute? = text(o, "command")?.let { SshRoute(it, text(o, "entry")) }

        private fun text(o: JSONObject, key: String): String? = (o.opt(key) as? String)?.ifBlank { null }

        private fun JSONObject.put(route: SshRoute) {
            put("command", route.command)
            route.entry?.let { put("entry", it) }
        }

        /** ssh's options that take a value. */
        private const val WITH_VALUE = "BbcDEeFIiJLlmOoPpQRSWw"

        /** The machine an ssh command names, without the user. */
        fun hostIn(command: String): String? {
            val typed = command.trim()
            val words = typed.substring((SSH.find(typed) ?: return null).range.last + 1).split(Regex("""\s+""")).filter { it.isNotEmpty() }.iterator()
            while (words.hasNext()) {
                val word = words.next()
                if (!word.startsWith("-")) return word.trim('"', '\'').removePrefix("ssh://").substringAfterLast('@').ifEmpty { null }
                val value = word.drop(1).indexOfFirst { it in WITH_VALUE }
                // Its value is the next word, unless it is attached.
                if (value >= 0 && value == word.length - 2 && words.hasNext()) words.next()
            }
            return null
        }

        /** [command] with a terminal on the other side, where [remote] runs instead of the login shell. */
        private fun ssh(command: String, keepAlive: Boolean, remote: String?): String {
            val typed = command.trim()
            val name = SSH.find(typed)
            val rest = remote?.let { " " + Sh.quote(it) }.orEmpty()
            // Another name for it (an alias of the entry machine): ssh takes options after the host too.
            if (name == null) return if (remote == null) typed else "$typed -t$rest"
            return typed.substring(0, name.range.last + 1) + " -t" + (if (keepAlive) " $ALIVE" else "") +
                typed.substring(name.range.last + 1) + rest
        }

        /**
         * [run], then a shell: also after Ctrl+C, which only ends [run]. The
         * title is for [PasswordTyper]: whatever asks for a password from here
         * on isn't ssh.
         */
        private fun afterLogin(run: String): String =
            """printf "\033]0;$LOGGED_IN\007"; trap : INT; $run; exec "${'$'}SHELL" -l"""

        /** ssh's own way to say that the connection failed or was lost, unless it says otherwise ([SshEnd]). */
        const val CONNECTION_FAILED = 255

        /** Whether the user's ssh settings, or [command], already say how to notice a lost connection. */
        fun setsKeepAlive(command: String, configs: List<String>): Boolean {
            val option = "ServerAliveInterval"
            return command.contains(option, ignoreCase = true) ||
                configs.any { c -> c.lineSequence().any { it.trimStart().startsWith(option, ignoreCase = true) } }
        }
    }
}
