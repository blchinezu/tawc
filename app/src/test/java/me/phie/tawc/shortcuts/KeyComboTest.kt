package me.phie.tawc.shortcuts

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeyComboTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val ctrlAltA = KeyCombo(KeyEvent.KEYCODE_A, ctrl = true, alt = true)

    @Test
    fun usable() {
        assertTrue(ctrlAltA.isUsable)
        assertTrue(KeyCombo(KeyEvent.KEYCODE_F5).isUsable)
        assertTrue(KeyCombo(KeyEvent.KEYCODE_SPACE, meta = true).isUsable)
        // Needed for typing.
        assertFalse(KeyCombo(KeyEvent.KEYCODE_A).isUsable)
        assertFalse(KeyCombo(KeyEvent.KEYCODE_A, shift = true).isUsable)
        // The modifiers themselves, and Android's own keys.
        assertFalse(KeyCombo(KeyEvent.KEYCODE_ALT_LEFT, ctrl = true, alt = true).isUsable)
        assertFalse(KeyCombo(KeyEvent.KEYCODE_BACK, alt = true).isUsable)
        assertFalse(KeyCombo(KeyEvent.KEYCODE_VOLUME_UP, ctrl = true).isUsable)
    }

    @Test
    fun text() {
        assertEquals("Ctrl+Alt+A", ctrlAltA.text)
        assertEquals("Ctrl+Alt+Shift+Super+F12", KeyCombo(KeyEvent.KEYCODE_F12, true, true, true, true).text)
        assertEquals("Ctrl+Page Up", KeyCombo(KeyEvent.KEYCODE_PAGE_UP, ctrl = true).text)
    }

    @Test
    fun parse() {
        assertEquals(ctrlAltA, KeyCombo.parse("CTRL+ALT+a"))
        assertEquals(KeyCombo(KeyEvent.KEYCODE_SPACE, shift = true, meta = true), KeyCombo.parse("LOGO+SHIFT+space"))
        assertEquals(KeyCombo(KeyEvent.KEYCODE_SEMICOLON, ctrl = true), KeyCombo.parse("CTRL+semicolon"))
        for (bad in listOf("", "a", "CTRL+", "HYPER+a", "CTRL+XF86AudioPlay")) assertNull(bad, KeyCombo.parse(bad))
    }

    @Test
    fun store() {
        val file = dir.root.resolve("shortcuts.json")
        val store = KeysStore(file)
        assertEquals(DistroKeys(), store.load())
        store.update("keepassxc") { it.with(listOf(Shortcut("autotype", "Trigger", ctrlAltA))) }
        store.update("other") { it.copy(types = true) }
        store.update("keepassxc") { it.copy(types = true) }
        store.update("keepassxc") { it.with(listOf(Shortcut("two", "Second", null))) }
        val keys = DistroKeys.parse(file.readText())!!
        assertEquals(store.load(), keys)
        assertEquals(
            ProgramKeys("keepassxc", listOf(Shortcut("autotype", "Trigger", ctrlAltA), Shortcut("two", "Second", null)), types = true),
            keys.of("keepassxc"),
        )
        assertEquals("keepassxc" to "autotype", keys.find(ctrlAltA)?.let { it.first.name to it.second.id })
        assertNull(keys.find(ctrlAltA.copy(shift = true)))
        // Written by someone else, as an import would.
        Thread.sleep(5)
        file.writeText("nonsense")
        assertEquals(DistroKeys(), store.load())
        store.update("a") { it.copy(types = true) }
        store.update("a") { it.copy(types = false) }
        assertFalse(file.exists())
        // No is an answer too.
        store.update("zen") { it.copy(location = false) }
        assertEquals(false, DistroKeys.parse(file.readText())!!.of("zen").location)
        assertNull(store.load().of("firefox").location)
        store.update("zen") { it.copy(location = null) }
        assertFalse(file.exists())
        assertEquals(DistroKeys(), store.load())
    }
}
