package me.phie.tawc.sync

import java.io.File
import java.io.RandomAccessFile

/**
 * What the user did with the package manager, from its own log: apt's
 * `history.log` or `pacman.log`. Only there it says whether a package was
 * asked for or came along, and whether it went because someone removed it.
 */
object PackageLog {
    data class Event(
        val command: String,
        /** Without those apt marked automatic; pacman's log doesn't tell. */
        val installed: List<String> = emptyList(),
        val removed: List<String> = emptyList(),
        val upgraded: Boolean = false,
    ) {
        private val words: List<String> get() = command.trim().split(Regex("\\s+"))

        /** The command was one to remove packages, not one that replaced some. */
        val removes: Boolean
            get() = when {
                words.first().substringAfterLast('/') in PACMAN ->
                    words.any { it == "--remove" || Regex("-R[a-z]*").matches(it) }
                // A window without a command line of its own.
                words.first().endsWith("synaptic") -> installed.isEmpty() && !upgraded
                else -> words.drop(1).any { it in REMOVE }
            }

        /** One of TAWC's own commands; [tawcWords] are the package names in its scripts. */
        fun isTawcs(base: Collection<String>, tawcWords: Set<String>): Boolean {
            if (APT_MARK in command || isBase(base)) return true
            val w = words
            return "--needed" in w && "--noconfirm" in w &&
                w.drop(1).filterNot { it.startsWith("-") }.all { it in tawcWords }
        }

        /** The install of the distro's [base] packages. */
        fun isBase(base: Collection<String>): Boolean = base.size >= 3 && words.count { it in base } >= 3
    }

    private val PACMAN = setOf("pacman", "yay", "paru")
    private val REMOVE = setOf("remove", "purge", "autoremove", "autopurge", "role='remove-packages'")

    /** In every apt command of TAWC's scripts (`TAWC_APT_OPTS`). */
    private const val APT_MARK = "DPkg::Lock::Timeout=600"

    /** Entries of `/var/log/apt/history.log`. */
    fun apt(text: String): List<Event> = text.split(Regex("\n\\s*\n")).mapNotNull { block ->
        var command: String? = null
        val installed = ArrayList<String>()
        val removed = ArrayList<String>()
        var upgraded = false
        for (line in block.lines()) {
            val value = line.substringAfter(": ", "")
            when (line.substringBefore(':')) {
                "Commandline" -> command = value
                "Install" -> installed += packages(value).filterNot { it.second }.map { it.first }
                "Remove", "Purge" -> removed += packages(value).map { it.first }
                "Upgrade" -> upgraded = true
            }
        }
        if (command.isNullOrBlank()) null else Event(command, installed, removed, upgraded)
    }

    /** `name:arch (version[, automatic]), ...`: names, and whether automatic. */
    private fun packages(list: String): List<Pair<String, Boolean>> =
        Regex("([^\\s,(]+) \\(([^)]*)\\)").findAll(list)
            .map { it.groupValues[1].substringBefore(':') to it.groupValues[2].endsWith("automatic") }.toList()

    private val RUNNING = Regex("""^\[[^]]*] \[PACMAN] Running '(.*)'$""")
    private val CHANGE = Regex("""^\[[^]]*] \[ALPM] (installed|removed|upgraded) (\S+) \(""")

    /** `/var/log/pacman.log`, from the install of the [base] packages on (what was before came with the image). */
    fun pacman(text: String, base: Collection<String>): List<Event> {
        val out = ArrayList<Event>()
        for (line in text.lineSequence()) {
            RUNNING.find(line)?.let {
                out += Event(it.groupValues[1])
                return@let
            }
            val (what, name) = CHANGE.find(line)?.destructured ?: continue
            val e = out.lastOrNull() ?: continue
            out[out.size - 1] = when (what) {
                "installed" -> e.copy(installed = e.installed + name)
                "removed" -> e.copy(removed = e.removed + name)
                else -> e.copy(upgraded = true)
            }
        }
        val start = out.indexOfLast { it.isBase(base) }
        return if (start >= 0) out.drop(start) else out
    }

    /** New text of a log, or all of it ([whole]) when it is new or was replaced. */
    class Read(val text: String, val whole: Boolean, val position: String)

    private const val TAIL = 256

    /** The position before anything: of a log that isn't there yet. */
    val START = "0 ${Json.hash(ByteArray(0))}"

    /** [log] since [position], which is the `position` of the read before; null when it can't be read. */
    fun read(log: File, position: String?): Read? = runCatching {
        RandomAccessFile(log, "r").use { f ->
            val length = f.length()
            fun bytes(from: Long, to: Long) = ByteArray((to - from).toInt()).also { f.seek(from); f.readFully(it) }
            fun mark(at: Long) = "$at ${Json.hash(bytes(maxOf(0, at - TAIL), at))}"
            val at = position?.substringBefore(' ')?.toLongOrNull()
            if (at != null && at <= length && mark(at) == position) {
                Read(bytes(at, length).decodeToString(), false, mark(length))
            } else {
                Read(bytes(0, length).decodeToString(), true, mark(length))
            }
        }
    }.getOrNull()
}
