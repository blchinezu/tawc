package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class JavaSupportTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun scaleIsAWholeNumber() {
        fun of(scale: Float) = RootfsEnv.javaScale(scale)["J2D_UISCALE"]
        assertEquals("1", of(0.5f))
        assertEquals("1", of(1.25f))
        assertEquals("2", of(1.5f))
        assertEquals("2", of(2f))
        assertEquals("3", of(3f))
    }

    @Test fun manDirsOnlyWithDpkg() {
        val arch = tmp.newFolder()
        ManDirs.apply(arch)
        assertFalse(File(arch, "usr").exists())
        val debian = tmp.newFolder()
        File(debian, "etc/dpkg").mkdirs()
        ManDirs.apply(debian)
        assertTrue(File(debian, "usr/share/man/man1").isDirectory)
        assertTrue(File(debian, "usr/share/man/man8").isDirectory)
    }
}
