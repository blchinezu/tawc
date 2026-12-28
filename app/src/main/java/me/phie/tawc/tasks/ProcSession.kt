package me.phie.tawc.tasks

import android.system.ErrnoException
import android.system.Os
import java.io.File

/**
 * What TAWC starts in a distro runs in a session of its own, which also
 * holds the process groups its programs make: ending all of it goes by
 * session, not by group.
 */
object ProcSession {
    fun signal(pid: Int, sig: Int) {
        if (pid <= 0) return
        try {
            Os.kill(pid, sig)
        } catch (_: ErrnoException) {
        }
    }

    /** The session [pid] is in, or null when it is gone. */
    fun of(pid: Int): Int? = runCatching { statField(File("/proc/$pid/stat").readText(), 3) }.getOrNull()

    fun pids(sid: Int): List<Int> =
        (File("/proc").listFiles() ?: emptyArray()).mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            pid.takeIf { runCatching { statField(File(dir, "stat").readText(), 3) == sid }.getOrDefault(false) }
        }

    /** Field [index] after the command name in /proc/<pid>/stat (0: state, 1: ppid, 2: pgrp, 3: session). */
    private fun statField(stat: String, index: Int): Int =
        stat.substring(stat.lastIndexOf(')') + 1).trim().split(' ')[index].toInt()
}
