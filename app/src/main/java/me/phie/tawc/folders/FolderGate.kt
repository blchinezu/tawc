package me.phie.tawc.folders

import android.content.Context
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.lock.DistroLock
import java.util.concurrent.ConcurrentHashMap

/**
 * "Always mount at start": the first program or terminal of a distro mounts
 * these folders, with one question for all of them, or none if the distro or
 * the tile was just unlocked. The program doesn't wait for the other
 * machines; only what goes into the folders does.
 */
internal object FolderGate {
    /** Distros that had their first program. */
    private val begun = ConcurrentHashMap.newKeySet<String>()

    fun done(): Set<String> = begun.toSet()

    fun anyDoneBesides(used: Set<String>): Boolean = begun.any { it !in used }

    /** Nothing of [id] runs any more: its next program is a first one again. */
    fun ended(id: String) {
        begun -= id
    }

    /** Whether [runFirst] has something to do before a program of [inst] starts. Reads a file. */
    private fun waiting(context: Context, inst: Installation): List<RemoteFolder> {
        if (inst.id in begun || inst.method != TawcrootMethod.KEY) return emptyList()
        val all = FolderStore(context).load(inst.id).sortedWith(RemoteFolder.BY_NAME)
        if (all.isNotEmpty()) begun += inst.id
        return all.filter { it.always && Folders.stateOf(inst.id, it.id).phase == Folders.Phase.OFF && Folders.hasTile(inst.id, it) }
    }

    /** Runs [action], the start of a program in [inst], once; without the folders if the user doesn't want them. Main thread. */
    fun runFirst(context: Context, inst: Installation, action: () -> Unit) {
        val folders = waiting(context, inst)
        val app = context.applicationContext
        fun mount() {
            for (f in folders) Folders.mount(inst.id, f) { wrong -> if (wrong != null) Folders.say(app.getString(R.string.folders_failed, f.name, wrong)) }
        }
        if (folders.isEmpty()) return action()
        if (DistroLock.answered(inst.id)) {
            mount()
            return action()
        }
        val title = app.getString(R.string.folders_unlock, folders.joinToString(", ") { it.name })
        FolderAsk.unlock(context, title) { ok ->
            if (ok) mount()
            action()
        }
    }
}
