package me.phie.tawc.keepass

import me.phie.tawc.keepass.KeePassStore.Lost
import me.phie.tawc.terminal.TestSeal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeePassVaultTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = Gcm.newKey()
    private val lock = KeePassVault.Lock.Fingerprint("alias", "a2V5")
    private val a = DatabaseLogin("/db/a.kdbx", "", "pa\"s\\s \u00fc\$x")
    private val b = DatabaseLogin("/db/b.kdbx", "/db/b.key", "")

    private fun vault() = KeePassVault(lock).with(a, key).with(b, key)
    private fun KeePassVault.opened(with: ByteArray = key) = logins(with).map { Triple(it.file, it.keyFile, it.password) }
    private fun of(vararg logins: DatabaseLogin) = logins.map { Triple(it.file, it.keyFile, it.password) }

    @Test fun oneKeyOpensAll() {
        val again = KeePassVault.parse(vault().toJson())!!
        assertEquals(lock, again.lock)
        assertEquals(of(a, b), again.opened())
        assertEquals(emptyList<Any>(), again.opened(Gcm.newKey()))
        assertFalse(vault().toJson().contains("pa\\\"s"))
    }

    @Test fun longOnesWithLineBreaksStayAsTheyAre() {
        val long = DatabaseLogin("/db/c.kdbx", "", "\u00fc\r\n x".repeat(6_000) + "\n")
        assertEquals(of(long), KeePassVault.parse(KeePassVault(lock).with(long, key).toJson())!!.opened())
    }

    @Test fun aBoxOpensOnlyForItsOwnFiles() {
        val v = vault()
        // The password of one must not be sent for another file, or with another key file.
        val swapped = v.copy(databases = v.databases.map { it.copy(file = "/db/evil.kdbx") } + v.databases[1].copy(keyFile = ""))
        assertEquals(emptyList<Any>(), swapped.opened())
    }

    @Test fun changeAndRemove() {
        val new = DatabaseLogin(a.file, "/db/a.key", "new")
        assertEquals(of(new, b), vault().with(new, key).opened())
        assertEquals(of(b), vault().without(a.file).opened())
    }

    @Test fun aRefusedOneIsNotTriedAgainUntilChanged() {
        val v = vault().refused(a, key)
        assertEquals(of(b), v.opened())
        assertTrue(KeePassVault.parse(v.toJson())!!.of(a.file)!!.refused)
        assertTrue(v.isUsable)
        assertFalse(v.refused(b, key).isUsable)
        assertEquals(of(a, b), v.with(a, key).opened())
        // Changed while KeePassXC was busy with the old one.
        val changed = vault().with(DatabaseLogin(a.file, "", "new"), key)
        assertEquals(changed, changed.refused(a, key))
    }

    @Test fun whatIsNoVault() {
        for (text in listOf("", "{}", "[]", "{\"lost\":\"TRIES\"}", "{\"alias\":\"a\"")) assertNull(text, KeePassVault.parse(text))
    }

    private fun store(name: String, seal: TestSeal = TestSeal()) = KeePassStore(File(tmp.root, name), seal)
    private fun KeePassStore.fill(password: String) = apply { save(KeePassVault(lockWith(password, key, ROUNDS)).with(a, key)) }
    private fun KeePassStore.openWith(password: String) = open(load()!!.lock as KeePassVault.Lock.Password, password)

    @Test fun behindTheLockPassword() {
        val seal = TestSeal()
        val store = store("one", seal).fill("long enough")
        assertArrayEquals(key, store.openWith("long enough"))
        assertNull(store.openWith("long enougH"))
        // The file on another device.
        seal.broken = true
        assertNull(store.openWith("long enough"))
    }

    @Test fun theyFollowANewLockPassword() {
        val stores = listOf(store("one").fill("old password"), store("two").fill("old password"), store("three").fill("another one"), store("none"))
        KeePassStore.moveAll(stores, "old password", "new password", ROUNDS)
        for (s in stores.take(2)) {
            assertNull(s.openWith("old password"))
            assertEquals(of(a), s.load()!!.opened(s.openWith("new password")!!))
        }
        assertNotNull(stores[2].openWith("another one"))
        assertFalse(stores[3].file.exists())
    }

    @Test fun droppedOnesSayWhy() {
        val store = store("one").fill("long enough")
        assertNull(store.lost())
        store.drop(Lost.TRIES)
        assertNull(store.load())
        assertEquals(Lost.TRIES, store.lost())
        // The first reason stays, a new password ends it.
        store.drop(Lost.PASSWORD)
        assertEquals(Lost.TRIES, store.lost())
        store.fill("long enough")
        assertNull(store.lost())
        // Removed by the user: nothing to say.
        store.update { it.without(a.file) }
        assertFalse(store.file.exists())
    }

    @Test fun fiveWrongTriesInARowDropThem() {
        val stores = listOf(store("one").fill("long enough"))
        val file = File(tmp.root, "tries")
        val behind = { stores.filter { it.load() != null } }
        // Each a new object, as after TAWC ended.
        fun wrong() = WrongTries(file).check(behind) { false }.left
        assertEquals(listOf(4, 3, 2, 1), List(4) { wrong() })
        assertTrue(WrongTries(file).check(behind) { true }.right)
        assertEquals(listOf(4, 3, 2, 1, 0), List(5) { wrong() })
        assertEquals(Lost.TRIES, stores[0].lost())
        // Nothing left to guard.
        assertNull(wrong())
        assertFalse(file.exists())
    }

    @Test fun aTryCountsBeforeItsAnswer() {
        val store = store("one").fill("long enough")
        val file = File(tmp.root, "tries")
        runCatching { WrongTries(file).check({ listOf(store) }) { error("TAWC was ended") } }
        assertEquals(3, WrongTries(file).check({ listOf(store) }) { false }.left)
    }

    private companion object {
        const val ROUNDS = 10
    }
}
