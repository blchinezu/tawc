package me.phie.tawc.debloat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
