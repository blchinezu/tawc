package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DriverCodeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun keepsTheFilesUntilAnUpdate() {
        DriverCode.prepare(tmp.root, "android 14, tawc 1")
        val code = File(tmp.root, "driver-code/0123abcd").apply { writeText("code") }
        DriverCode.prepare(tmp.root, "android 14, tawc 1")
        assertEquals("code", code.readText())
        DriverCode.prepare(tmp.root, "android 15, tawc 1")
        assertFalse(code.exists())
        assertTrue(code.parentFile!!.isDirectory)
    }

    @Test fun startsOverAfterAnInterruptedStart() {
        val code = File(tmp.root, "driver-code/0123abcd").apply { parentFile!!.mkdirs(); writeText("code") }
        DriverCode.prepare(tmp.root, "x")
        assertFalse(code.exists())
    }
}
