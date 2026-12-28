package me.phie.tawc.install

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Distros that must not start guest processes right now: while
 * [DistroExporter] snapshots one, while [ManageBindsActivity] closes one
 * and changes its binds, and during its Exit. Process-wide and in-memory:
 * if the app dies meanwhile the mark goes with it, which is correct
 * because none of them leaves the distro half changed.
 *
 * Enforced in one spot, [TawcrootMethod]'s per-spawn prepare step,
 * which every tawcroot spawn surface (broker RUNINSIDE, terminal tabs,
 * launcher, remote access, Run command, install steps) goes through.
 * Export is tawcroot-only, so no other method needs the check.
 */
object DistroBusy {
    /** Distro to what is going on, for the message. */
    private val busy = ConcurrentHashMap<String, String>()
    private val bypass = ThreadLocal<Boolean>()

    const val EXPORT = "is being exported; try again when the export finishes"
    const val EXIT = "is being closed; try again in a moment"
    const val BINDS = "is being closed to change its binds; try again in a moment"

    /** Mark [id] busy, [why] being the end of "distro 'x' ...". False if it already was. */
    fun mark(id: String, why: String): Boolean = busy.putIfAbsent(id, why) == null

    fun clear(id: String) {
        busy.remove(id)
    }

    fun isBusy(id: String): Boolean = busy.containsKey(id)

    /** Throw if [id] is busy, unless this thread is inside [bypassing]. */
    fun check(id: String) {
        val why = busy[id] ?: return
        if (bypass.get() != true) throw IOException("distro '$id' $why")
    }

    /** Run [block] with the busy check disabled on this thread — the
     *  exporter's own link-store recovery spawn. */
    fun <T> bypassing(block: () -> T): T {
        bypass.set(true)
        try {
            return block()
        } finally {
            bypass.remove()
        }
    }
}
