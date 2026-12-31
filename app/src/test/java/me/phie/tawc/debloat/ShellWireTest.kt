package me.phie.tawc.debloat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ShellWireTest {
    @Test
    fun requestsAndReplies() {
        val r = ShellWire.Request(3, "disable", 0, "com.android.egg")
        assertEquals(r, ShellWire.request(r.line()))
        assertNull(ShellWire.request("3\tdisable\t0\tcom.a; reboot"))
        assertNull(ShellWire.request("3\tdisable\t0"))
        assertNull(ShellWire.request(""))
        assertEquals("AB:01", ShellWire.request(ShellWire.Request(4, "unpair", 0, "AB:01").line())?.target)
        assertEquals(ShellWire.Reply(3, null), ShellWire.parse(ShellWire.reply(3, null)))
        assertEquals(ShellWire.Reply(3, "two lines"), ShellWire.parse(ShellWire.reply(3, "two\n\tlines ")))
        assertEquals(ShellWire.Reply(3, "failed"), ShellWire.parse(ShellWire.reply(3, "")))
        assertNull(ShellWire.parse("connected to 127.0.0.1:40000"))
    }

    @Test
    fun repliesWithAValue() {
        assertEquals(ShellWire.Reply(5, null, "1234"), ShellWire.parse(ShellWire.reply(5, null, "1234")))
        assertEquals(ShellWire.Reply(5, null, ""), ShellWire.parse("TAWC\t5\tok"))
    }

    @Test
    fun aFilesBytesAfterItsLine() {
        val bytes = byteArrayOf(10, 0, 13, 10, -1, 9)
        val input = ByteArrayInputStream("a\tb\n".toByteArray() + bytes + "next\n".toByteArray())
        assertEquals("a\tb", ShellWire.line(input))
        val out = ByteArrayOutputStream()
        assertTrue(ShellWire.pass(input, bytes.size.toLong(), out))
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals("next", ShellWire.line(input))
        assertNull(ShellWire.line(input))
        assertFalse(ShellWire.pass(input, 1, null))
    }

    @Test
    fun bytesNobodyTakesAreReadAllTheSame() {
        val input = ByteArrayInputStream(ByteArray(200_000) + "next\n".toByteArray())
        val broken = object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("Broken pipe")
        }
        assertTrue(ShellWire.pass(input, 200_000, broken))
        assertEquals("next", ShellWire.line(input))
    }

    @Test
    fun theSessionAndroidMade() {
        assertEquals("1834", ShellWire.session("Success: created install session [1834]\n"))
        assertNull(ShellWire.session("Error: nope"))
    }

    @Test
    fun fingerprintAsAndroidWritesIt() {
        // MD5 of "abc".
        assertEquals("90:01:50:98:3C:D2:4F:B0:D6:96:3F:7D:28:E1:7F:72", ShellWire.fingerprint("YWJj TAWC@Test\n"))
    }

    @Test
    fun androidsReasons() {
        assertNull(ShellWire.failure(0, "Package com.android.egg new state: disabled-user\n"))
        assertNull(ShellWire.failure(0, "Package com.android.egg installed for user: 0\n"))
        // Samsung, One UI 8.
        assertEquals(
            "Shell cannot change component state for null to 3",
            ShellWire.failure(
                255,
                "\nException occurred while executing 'disable-user':\njava.lang.SecurityException: Shell cannot change component state for null to 3\n\tat com.android.server.pm.X.y(X.java:1)\n",
            ),
        )
        assertEquals("Failure [not installed for 0]", ShellWire.failure(0, "Failure [not installed for 0]"))
        assertEquals(
            "Package com.x doesn't exist",
            ShellWire.failure(1, "android.content.pm.PackageManager\$NameNotFoundException: Package com.x doesn't exist"),
        )
        assertEquals("exit code 2", ShellWire.failure(2, ""))
    }
}
