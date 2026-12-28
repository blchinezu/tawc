package me.phie.tawc.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Keep awake": whether [SessionService] holds its CPU/Wi-Fi locks,
 * by the user's toggle, one per distro, or for the length of some work
 * ([hold]).
 * Manual, off by default, and never outlives the service — a new
 * service lifetime starts released. See notes/session-service.md.
 *
 * Main thread only.
 */
object SessionWake {
    private val state = MutableStateFlow<Set<String>>(emptySet())
    private val up = MutableStateFlow(false)
    private val lockState = MutableStateFlow(false)
    private var service: Any? = null
    /** Work that keeps the phone awake for its own duration (an app install). */
    private val holders = HashSet<Any>()

    /** Whose notification the user turned it on in: distro ids, or [SessionSummary.OWN]. */
    val held: StateFlow<Set<String>> = state.asStateFlow()

    /** The service should hold its locks: the toggle, or any [hold]. */
    val locked: StateFlow<Boolean> = lockState.asStateFlow()

    /** A service is up, so the toggle means something. */
    val available: StateFlow<Boolean> = up.asStateFlow()

    fun set(key: String, on: Boolean) {
        state.value = if (on && up.value) state.value + key else state.value - key
        update()
    }

    /** Only [keys] still run: the others' go with them. */
    internal fun retain(keys: Set<String>) {
        state.value = state.value intersect keys
        update()
    }

    /** Keep the phone awake until [release] with the same [token]. */
    fun hold(token: Any) {
        holders += token
        update()
    }

    fun release(token: Any) {
        holders -= token
        update()
    }

    private fun update() {
        lockState.value = up.value && (state.value.isNotEmpty() || holders.isNotEmpty())
    }

    internal fun serviceStarted(token: Any) {
        service = token
        state.value = emptySet()
        up.value = true
        update()
    }

    /** Only [token]'s own stop counts — a successor may already be up. */
    internal fun serviceStopped(token: Any) {
        if (service !== token) return
        service = null
        up.value = false
        state.value = emptySet()
        update()
    }
}
