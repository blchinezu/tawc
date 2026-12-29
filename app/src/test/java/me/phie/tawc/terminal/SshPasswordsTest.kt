package me.phie.tawc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SshPasswordsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val route = SshRoute("ssh me@box", entry = "ssh me@home")
    private val secrets = SshSecrets().with(false, SshSlot.MACHINE, route, "one").with(false, SshSlot.ENTRY, route, "two")

    @Test
    fun onlyForTheWayTheyWereGivenFor() {
        assertEquals("one", secrets.get(false, SshSlot.MACHINE, route))
        assertEquals("two", secrets.get(false, SshSlot.ENTRY, route))
        assertNull(secrets.get(true, SshSlot.MACHINE, route))
        val elsewhere = route.copy(entry = "ssh me@evil")
        assertNull(secrets.get(false, SshSlot.ENTRY, elsewhere))
        assertNull(secrets.get(false, SshSlot.MACHINE, elsewhere))
        assertEquals("two", secrets.get(false, SshSlot.ENTRY, route.copy(command = "ssh other")))
        assertNull(secrets.get(false, SshSlot.MACHINE, SshRoute("ssh me@box")))
    }

    @Test
    fun keptApartAndNotReadable() {
        val seal = TestSeal()
        val p = SshPasswords(File(tmp.root, "p.json"), seal)
        p.set("a", secrets)
        p.set("b", SshSecrets().with(true, SshSlot.MACHINE, route, "three"))
        assertEquals(secrets, p.get("a"))
        assertFalse(p.file.readText().contains("one"))
        assertFalse(secrets.toString().contains("one"))
        // A key that is gone for now takes nothing away.
        seal.broken = true
        assertTrue(p.get("a").isEmpty)
        p.edit { here, _ -> here.also { assertEquals(mapOf("a" to null, "b" to null), it) } }
        seal.broken = false
        assertEquals(secrets, p.get("a"))
        p.set("a", SshSecrets())
        p.retain(emptySet())
        assertFalse(p.file.exists())
    }
}
