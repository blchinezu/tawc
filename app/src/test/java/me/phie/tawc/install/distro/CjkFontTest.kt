package me.phie.tawc.install.distro

import me.phie.tawc.install.Installation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The CJK font hint a China mirror pick shows. */
class CjkFontTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `every shipped distro has a command for its package manager`() {
        for (distro in DistroRegistry.all) {
            val expected = when (distro.key) {
                Installation.DISTRO_ARCH, Installation.DISTRO_MANJARO -> "pacman -S noto-fonts-cjk"
                Installation.DISTRO_DEBIAN_SID, Installation.DISTRO_UBUNTU -> "apt-get install -y fonts-noto-cjk"
                Installation.DISTRO_VOID -> "xbps-install -S noto-fonts-cjk"
                else -> error("no expectation for ${distro.key}")
            }
            assertEquals(distro.key, expected, cjkFontCommand(distro))
        }
    }

    @Test
    fun `china presets use the id the hint checks`() {
        for (distro in DistroRegistry.all) {
            for (region in distro.mirrorRegions.filter { it.label == "China" }) {
                assertEquals(distro.key, CHINA_MIRROR_REGION_ID, region.id)
            }
        }
    }

    @Test
    fun `an installed noto cjk font skips the hint`() {
        val rootfs = tmp.newFolder("rootfs")
        assertFalse(hasCjkFont(rootfs))
        File(rootfs, "usr/share/fonts/opentype/noto").mkdirs()
        File(rootfs, "usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc").writeText("")
        assertTrue(hasCjkFont(rootfs))
    }
}
