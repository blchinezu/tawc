package me.phie.tawc.compositor

import org.junit.Assert.assertEquals
import org.junit.Test

class WindowRegistryTest {
    private var last: List<OpenWindow> = emptyList()
    private val registry = WindowRegistry { last = it }

    private fun open(id: String, pid: Int) =
        registry.updateMetadata(id, "t", "app", "app", "App", "", "test", pid, false)

    @Test
    fun `an Activity can be visible before its window is known`() {
        registry.setVisible("a", true)
        assertEquals(emptyList<OpenWindow>(), last)
        open("a", 7)
        assertEquals(listOf(true to 7), last.map { it.visible to it.pid })
    }

    @Test
    fun `visibility survives title changes and follows the Activity`() {
        open("a", 7)
        assertEquals(listOf(false), last.map { it.visible })
        registry.setVisible("a", true)
        open("a", 7)
        assertEquals(listOf(true), last.map { it.visible })
        registry.setVisible("a", false)
        assertEquals(listOf(false), last.map { it.visible })
    }

    @Test
    fun `removing a window reports it`() {
        open("a", 7)
        open("b", 8)
        registry.remove("a")
        assertEquals(listOf("b"), last.map { it.activityId })
    }
}
