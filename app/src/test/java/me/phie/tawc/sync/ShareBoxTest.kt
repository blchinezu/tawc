package me.phie.tawc.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareBoxTest {
    private val salt = ShareBox.Salt("0123456789abcdef".repeat(2), 1000)
    private val box = ShareBox.of("the right one", salt)
    private val text = "some text".toByteArray()

    @Test
    fun opensWhatItClosed() {
        val file = box.close("work/a", text)
        assertTrue(text.contentEquals(box.open("work/a", file)))
        assertNull(box.open("work/b", file))
        assertFalse(file.contentEquals(box.close("work/a", text)))
        val header = ShareBox.header(file)!!
        assertEquals(salt, header.salt)
        assertTrue(box.fits(header))
        assertFalse(ShareBox.of("another one", salt).fits(header))
        assertNull(ShareBox.of("another one", salt).open("work/a", file))
    }

    @Test
    fun iconsAreTheSameEverywhere() {
        val hash = Json.hash(text)
        assertTrue(box.closeIcon(hash, text).contentEquals(box.closeIcon(hash, text)))
        assertTrue(text.contentEquals(box.openIcon(hash, box.closeIcon(hash, text))))
        assertNull(box.openIcon("0".repeat(32), box.closeIcon(hash, text)))
        // Neither can stand in for the other kind.
        assertNull(box.open(box.iconName(hash), box.closeIcon(hash, text)))
        assertNotEquals(box.iconName(hash), ShareBox.of("another one", salt).iconName(hash))
    }

    @Test
    fun headersOfOtherFiles() {
        val file = box.close("work/a", text)
        for (bad in listOf(ByteArray(0), "{\"format\": 1}".toByteArray(), "TAWCSYNC".toByteArray(), file.copyOf(40))) assertNull(ShareBox.header(bad))
        // Plain is no version of this, and rounds without end aren't tried.
        assertNull(ShareBox.header(file.copyOf().also { it[8] = 1 }))
        assertNull(ShareBox.header(file.copyOf().also { it[9] = 0x7f }))
        assertTrue(runCatching { ShareBox.header(file.copyOf().also { it[8] = 3 }) }.exceptionOrNull() is ShareBox.TooNew)
    }

    @Test
    fun theSlowestKeyGoesFirst() {
        val fast = ShareBox.Salt("0".repeat(32), 1000)
        val slow = ShareBox.Salt("f".repeat(32), 2000)
        assertEquals(listOf(slow, fast, salt), listOf(salt, fast, slow).sorted())
        assertEquals(Passphrase("x").copy(replaces = setOf("y")).salt(1000).rounds, 1000)
        val p = Passphrase("x")
        assertEquals(p.salt(1000), p.salt(1000))
        assertNotEquals(p.salt(1000), p.copy(text = "z").salt(1000))
    }
}
