package me.phie.tawc.tasks

import java.util.concurrent.ConcurrentHashMap

/**
 * TAWC's own helper processes inside a rootfs (the audio stack, the
 * session bus). They serve programs and must not count as programs: a
 * distro whose only processes are these has nothing running. Each is
 * registered by the pid of its session leader; descendants count too.
 */
object GuestServices {
    private val leaders = ConcurrentHashMap.newKeySet<Int>()

    fun add(pid: Int) {
        if (pid > 0) leaders += pid
    }

    fun remove(pid: Int) {
        leaders -= pid
    }

    /** [processes] without the services and everything they started. */
    fun withoutServices(processes: List<ProcessInfo>): List<ProcessInfo> {
        if (leaders.isEmpty()) return processes
        val parent = processes.associate { it.pid to it.parentPid }
        fun isService(pid: Int): Boolean {
            var p = pid
            repeat(64) {
                if (p in leaders) return true
                p = parent[p] ?: return false
            }
            return false
        }
        return processes.filterNot { isService(it.pid) }
    }

    /** Unit tests only. */
    internal fun resetForTest() = leaders.clear()
}
