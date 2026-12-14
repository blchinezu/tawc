package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class LinuxTimezoneTest {
    @get:Rule val tmp = TemporaryFolder()

    private val berlin = "/usr/share/zoneinfo/Europe/Berlin"

    /** A rootfs with tzdata files for a few zones. */
    private fun rootfs(): File {
        val r = tmp.newFolder()
        File(r, "etc").mkdirs()
        for (z in listOf("Etc/UTC", "Europe/Berlin", "Europe/Paris", "Asia/Tokyo", "Etc/GMT-2")) {
            File(r, "usr/share/zoneinfo/$z").apply { parentFile!!.mkdirs() }.writeText("TZif")
        }
        return r
    }

    private fun link(r: File) = File(r, "etc/localtime").toPath()
    private fun target(r: File) = Files.readSymbolicLink(link(r)).toString()
    private fun setLink(r: File, to: String) = Files.createSymbolicLink(link(r), Paths.get(to))

    @Test
    fun missingLinkFollowsAndroid() {
        val r = rootfs()
        assertTrue(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertEquals(berlin, target(r))
        assertEquals(berlin, File(r, LinuxTimezone.MARKER).readText().trim())
        assertFalse(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
    }

    @Test
    fun utcLinkIsReplacedAndDebianTimezoneFileKept() {
        val r = rootfs()
        setLink(r, "/usr/share/zoneinfo/Etc/UTC")
        File(r, "etc/timezone").writeText("Etc/UTC\n")
        assertTrue(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertEquals(berlin, target(r))
        assertEquals("Europe/Berlin\n", File(r, "etc/timezone").readText())
    }

    @Test
    fun userChoiceIsLeftAlone() {
        val r = rootfs()
        setLink(r, "/usr/share/zoneinfo/Asia/Tokyo")
        assertFalse(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertEquals("/usr/share/zoneinfo/Asia/Tokyo", target(r))
    }

    @Test
    fun tawcsOwnLinkFollowsChanges() {
        val r = rootfs()
        LinuxTimezone.apply(r, "Europe/Berlin", 3600)
        assertTrue(LinuxTimezone.apply(r, "Europe/Paris", 3600))
        assertEquals("/usr/share/zoneinfo/Europe/Paris", target(r))
        // The user then picks their own: TAWC stops following.
        Files.delete(link(r))
        setLink(r, "/usr/share/zoneinfo/Asia/Tokyo")
        assertFalse(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertEquals("/usr/share/zoneinfo/Asia/Tokyo", target(r))
    }

    @Test
    fun matchingLinkIsAdopted() {
        val r = rootfs()
        setLink(r, berlin)
        assertTrue(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertTrue(LinuxTimezone.apply(r, "Europe/Paris", 3600))
        assertEquals("/usr/share/zoneinfo/Europe/Paris", target(r))
    }

    @Test
    fun regularFileIsTheUsers() {
        val r = rootfs()
        File(r, "etc/localtime").writeText("TZif")
        assertFalse(LinuxTimezone.apply(r, "Europe/Berlin", 3600))
        assertFalse(Files.isSymbolicLink(link(r)))
    }

    @Test
    fun missingZoneFallsBackToWholeHourOffset() {
        val r = rootfs()
        assertEquals("/usr/share/zoneinfo/Etc/GMT-2", LinuxTimezone.targetFor(r, "Africa/Cairo", 7200))
        assertEquals("/usr/share/zoneinfo/Etc/UTC", LinuxTimezone.targetFor(r, "Atlantic/Nowhere", 0))
        assertNull(LinuxTimezone.targetFor(r, "Asia/Kolkata", 19800))
        assertNull(LinuxTimezone.targetFor(r, "../../etc/passwd", 3600))
        assertFalse(LinuxTimezone.apply(r, "Asia/Kolkata", 19800))
    }

    @Test
    fun knowsUtcSpellings() {
        assertTrue(LinuxTimezone.isUtc("/usr/share/zoneinfo/Etc/UTC"))
        assertTrue(LinuxTimezone.isUtc("../usr/share/zoneinfo/UTC"))
        assertTrue(LinuxTimezone.isUtc("/usr/share/zoneinfo/Etc/Universal"))
        assertFalse(LinuxTimezone.isUtc("/usr/share/zoneinfo/Europe/London"))
    }
}
