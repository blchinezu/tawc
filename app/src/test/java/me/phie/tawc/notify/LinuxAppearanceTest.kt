package me.phie.tawc.notify

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
