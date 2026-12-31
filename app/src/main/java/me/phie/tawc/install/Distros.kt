package me.phie.tawc.install

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.phie.tawc.ops.OperationsRegistry

/** The installed distros as last read, for the pages; follows every change [InstallationStore] makes. */
object Distros {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asked = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow<List<Installation>?>(null)

    /** Null until they were read first. */
    val all: StateFlow<List<Installation>?> get() = state

    fun init(context: Context) {
        val store = InstallationStore(context.applicationContext)
        scope.launch {
            for (x in asked) {
                val list = runCatching { store.list() }.getOrNull() ?: continue
                state.value = list
                if (list.any { it.color == null && it.state == Installation.State.READY }) {
                    DistroColors.again()
                    DistroColors.assign(context)
                }
            }
        }
        // An install or a deletion ends without writing anything after it.
        scope.launch { OperationsRegistry.ops.collect { changed() } }
        changed()
    }

    /** Something was written or deleted. Any thread. */
    fun changed() {
        asked.trySend(Unit)
    }

    /** As last read, or read now. */
    fun now(context: Context): List<Installation> = state.value ?: InstallationStore(context).list()

    fun get(id: String): Installation? = state.value?.firstOrNull { it.id == id }
}
