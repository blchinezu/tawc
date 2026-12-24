package me.phie.tawc.tasks

import java.util.concurrent.ConcurrentHashMap

/**
 * TAWC's own helper processes inside a rootfs (the audio stack, the
 * session bus). They serve programs and must not count as programs: a
 * distro whose only processes are these has nothing running. Each is
 * registered by the pid of its session leader; descendants count too.
 *
 * Background helpers that detach and never quit by themselves
 * ([isHelper]) don't count either: the session bus starts gvfsd, which
 * stays as long as the bus does.
 */
object GuestServices {
    private val leaders = ConcurrentHashMap.newKeySet<Int>()

    fun add(pid: Int) {
        if (pid > 0) leaders += pid
    }

    fun remove(pid: Int) {
        leaders -= pid
    }

    /** The session leaders of all services. */
    fun leaders(): IntArray = leaders.toIntArray()

    /** [processes] without the services and everything they started. */
    fun withoutServices(processes: List<ProcessInfo>): List<ProcessInfo> {
        val parent = processes.associate { it.pid to it.parentPid }
        fun isService(pid: Int): Boolean {
            var p = pid
            repeat(64) {
                if (p in leaders) return true
                p = parent[p] ?: return false
            }
            return false
        }
        return processes.filterNot { isService(it.pid) || isHelper(it) }
    }

    /**
     * [withoutServices] for one process [p] while the others may come and
     * go: [parentOf] reads a pid's parent now, null if it can't. False
     * also where that leaves it unclear (the distro lock takes a program
     * for an unlock), as for a process that ended meanwhile.
     */
    internal fun isProgram(p: ProcessInfo, parentOf: (Int) -> Int?): Boolean {
        if (p.cmdline.isBlank() || isHelper(p)) return false
        var child = 0
        var pid = p.pid
        repeat(64) {
            if (pid in leaders) return false
            val parent = parentOf(pid)
            if (parent == null) {
                // No service above it if this is a process TAWC may not
                // see (init, Android's zygote), and not one that just ended.
                return pid != p.pid && parentOf(child) == pid
            }
            child = pid
            pid = parent
        }
        return false
    }

    /**
     * By name, not by session: programs with windows (Files, a text
     * editor) can be started by the bus too, and those do count.
     */
    private fun isHelper(p: ProcessInfo): Boolean =
        p.displayCommand in HELPERS || HELPER_PREFIXES.any { p.displayCommand.startsWith(it) } ||
            // Left running by pacman-key; the user's own agent counts.
            (p.displayCommand == "gpg-agent" && "/etc/pacman.d/gnupg" in p.guestCommand)

    private val HELPERS = setOf("gvfsd", "dconf-service", "goa-daemon", "goa-identity-service", "xdg-permission-store")
    private val HELPER_PREFIXES = listOf("gvfsd-", "gvfs-")

    /** Unit tests only. */
    internal fun resetForTest() = leaders.clear()
}
