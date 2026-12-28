package me.phie.tawc.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the question before closing a distro lists besides windows and terminals. */
class GuestServicesNamesTest {
    private fun p(pid: Int, parent: Int, name: String) =
        ProcessInfo(pid, parent, "a", null, name, name, "/", name, name, requiresSu = false)

    @Test
    fun oneNamePerTree() {
        val procs = listOf(
            // A window and a terminal stand for their whole tree.
            p(10, 1, "bash"), p(11, 10, "zen"), p(12, 11, "Web Content"),
            p(20, 1, "bash"), p(21, 20, "htop"),
            // Started by a shell that waits for it.
            p(30, 1, "bash"), p(31, 30, "oosplash"), p(32, 31, "soffice.bin"),
            // Twice the same, detached.
            p(40, 1, "ttyd"), p(41, 2, "ttyd"),
            // Only a shell.
            p(50, 1, "sh"),
        )
        assertEquals(listOf("oosplash", "ttyd", "sh"), GuestServices.namesOf(procs, setOf(11, 20)))
        assertEquals(emptyList<String>(), GuestServices.namesOf(emptyList(), emptySet()))
    }
}
