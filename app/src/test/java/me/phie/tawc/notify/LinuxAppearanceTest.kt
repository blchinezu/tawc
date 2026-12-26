package me.phie.tawc.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LinuxAppearanceTest {
    @Test
    fun addsGroupToEmptyFile() {
        assertEquals("[Settings]\ngtk-application-prefer-dark-theme=1\n", LinuxAppearance.withPreferDark("", true))
    }

    @Test
    fun replacesExistingKeyAndKeepsTheRest() {
        val ini = "[Settings]\ngtk-font-name=Sans 11\ngtk-application-prefer-dark-theme = 1\n[Other]\nx=1\n"
        assertEquals(
            "[Settings]\ngtk-font-name=Sans 11\ngtk-application-prefer-dark-theme=0\n[Other]\nx=1\n",
            LinuxAppearance.withPreferDark(ini, false),
        )
    }

    @Test
    fun addsKeyToExistingGroup() {
        assertEquals(
            "[Other]\ny=2\n[Settings]\ngtk-application-prefer-dark-theme=1\ngtk-font-name=Sans 11\n",
            LinuxAppearance.withPreferDark("[Other]\ny=2\n[Settings]\ngtk-font-name=Sans 11\n", true),
        )
    }

    @Test
    fun appendsGroupAfterOthers() {
        assertEquals(
            "[Other]\ny=2\n\n[Settings]\ngtk-application-prefer-dark-theme=0\n",
            LinuxAppearance.withPreferDark("[Other]\ny=2\n", false),
        )
    }

    @Test
    fun keepsAUserValueWhenNotReplacing() {
        val ini = "[Settings]\ngtk-double-click-distance=10\n"
        assertEquals(ini, LinuxAppearance.withSetting(ini, "gtk-double-click-distance", "48", replace = false))
    }

    @Test
    fun addsAMissingValueWhenNotReplacing() {
        assertEquals(
            "[Settings]\ngtk-double-click-distance=48\ngtk-application-prefer-dark-theme=1\n",
            LinuxAppearance.withSetting(
                "[Settings]\ngtk-application-prefer-dark-theme=1\n", "gtk-double-click-distance", "48", replace = false,
            ),
        )
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private fun gtkCss(rootfs: File) = File(rootfs, "root/.config/gtk-4.0/gtk.css")

    @Test
    fun filesIconRuleIsAddedOnceAndKeepsTheRest() {
        val rootfs = tmp.root
        LinuxAppearance.writeGtk4(rootfs)
        assertFalse(gtkCss(rootfs).exists()) // not a distro yet
        File(rootfs, "usr").mkdir()
        gtkCss(rootfs).parentFile!!.mkdirs()
        gtkCss(rootfs).writeText("window { color: red; }")
        LinuxAppearance.writeGtk4(rootfs)
        val once = gtkCss(rootfs).readText()
        assertTrue(once.startsWith("window { color: red; }\n/* From TAWC"))
        assertTrue(once.endsWith(LinuxAppearance.FILES_ICON_RULE + "\n"))
        LinuxAppearance.writeGtk4(rootfs)
        assertEquals(once, gtkCss(rootfs).readText())
    }

    @Test
    fun aUsersOwnIconRuleAndThemeLinkStay() {
        val own = ".nautilus-image { filter: drop-shadow(0 2px 2px black); }\n"
        assertEquals(own, LinuxAppearance.withFilesIconRule(own))
        val rootfs = tmp.root
        File(rootfs, "usr").mkdir()
        val theme = tmp.newFile("theme.css").apply { writeText("theme") }
        gtkCss(rootfs).parentFile!!.mkdirs()
        Files.createSymbolicLink(gtkCss(rootfs).toPath(), theme.toPath())
        LinuxAppearance.writeGtk4(rootfs)
        assertEquals("theme", theme.readText())
    }
}
