package me.phie.tawc.install.distro

import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.distro.apt.AptCommon
import me.phie.tawc.install.distro.arch.ArchLinuxArm
import me.phie.tawc.install.distro.arch.ArchLinuxX86_64
import me.phie.tawc.install.distro.debian.DebianSidAarch64
import me.phie.tawc.install.distro.manjaro.ManjaroArm
import me.phie.tawc.install.distro.ubuntu.Ubuntu2404
import me.phie.tawc.install.distro.ubuntu.Ubuntu2404Aarch64
import me.phie.tawc.install.distro.ubuntu.Ubuntu2404X86_64
import me.phie.tawc.install.distro.voidlinux.VoidCommon
import me.phie.tawc.install.distro.voidlinux.VoidLinuxAarch64
import me.phie.tawc.install.distro.voidlinux.VoidLinuxX86_64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mirror presets and how each family renders them. The load-bearing
 * case is [defaultsAreUnchanged]: an install whose user never picks a
 * mirror must get exactly the config it got before the setting existed.
 */
class MirrorRegionTest {

    @Test
    fun defaultsAreUnchanged() {
        // Verbatim copies of each distro's mirror list before presets.
        assertEquals(
            listOf(
                "Server = https://fl.us.mirror.archlinuxarm.org/\$arch/\$repo",
                "Server = https://ca.us.mirror.archlinuxarm.org/\$arch/\$repo",
                "Server = http://mirror.archlinuxarm.org/\$arch/\$repo",
                "Server = http://nj.us.mirror.archlinuxarm.org/\$arch/\$repo",
                "Server = http://de.mirror.archlinuxarm.org/\$arch/\$repo",
                "Server = http://fr.mirror.archlinuxarm.org/\$arch/\$repo",
            ).joinToString("\n"),
            ArchLinuxArm.mirrorConfig(null),
        )
        assertEquals(
            "Server = https://geo.mirror.pkgbuild.com/\$repo/os/\$arch",
            ArchLinuxX86_64.mirrorConfig(null),
        )
        assertEquals(
            listOf(
                "Server = https://mirror.alwyzon.net/manjaro/arm-testing/\$repo/\$arch",
                "Server = https://manjaro.repo.cure.edu.uy/arm-testing/\$repo/\$arch",
                "Server = https://mirror.futureweb.be/manjaro/arm-testing/\$repo/\$arch",
                "Server = https://ftp.linux.org.tr/manjaro/arm-testing/\$repo/\$arch",
                "Server = https://mirrors.dotsrc.org/manjaro/arm-testing/\$repo/\$arch",
            ).joinToString("\n"),
            ManjaroArm.mirrorConfig(null),
        )
        assertEquals("http://deb.debian.org/debian", DebianSidAarch64.mirrorConfig(null))
        assertEquals(
            "repository=https://repo-fastly.voidlinux.org/current/aarch64",
            VoidCommon.repositoryConf(VoidLinuxAarch64.mirrorConfig(null), null),
        )
        assertEquals(
            "repository=https://repo-fastly.voidlinux.org/current",
            VoidCommon.repositoryConf(VoidLinuxX86_64.mirrorConfig(null), null),
        )
        // The deb822 stanza Debian's configure wrote before suites/components became lists.
        assertEquals(
            "Types: deb\nURIs: http://deb.debian.org/debian\nSuites: sid\nComponents: main\n" +
                "Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp",
            AptCommon.sourcesBody(
                "http://deb.debian.org/debian", listOf("sid"), listOf("main"),
                "/usr/share/keyrings/debian-archive-keyring.pgp",
            ),
        )
    }

    @Test
    fun ubuntuDefaultsUseTheRightArchive() {
        // arm64 is a ports architecture: archive.ubuntu.com has no arm64 tree.
        assertEquals("http://ports.ubuntu.com/ubuntu-ports", Ubuntu2404Aarch64.mirrorConfig(null))
        assertEquals("http://archive.ubuntu.com/ubuntu", Ubuntu2404X86_64.mirrorConfig(null))
        assertTrue(Ubuntu2404Aarch64.mirrorRegions.all { r -> r.servers.all { it.endsWith("/ubuntu-ports") } })
        assertTrue(Ubuntu2404X86_64.mirrorRegions.all { r -> r.servers.all { it.endsWith("/ubuntu") } })
        assertEquals(
            "Types: deb\nURIs: http://ports.ubuntu.com/ubuntu-ports\n" +
                "Suites: noble noble-updates noble-security\nComponents: main universe\nSigned-By: /k",
            AptCommon.sourcesBody(
                Ubuntu2404Aarch64.mirrorConfig(null), Ubuntu2404.SUITES, Ubuntu2404.COMPONENTS, "/k",
            ),
        )
    }

    @Test
    fun unknownRegionFallsBackToTheDefault() {
        for (distro in DistroRegistry.all) {
            assertNull("${distro.key}/${distro.androidAbi}", distro.resolveMirrorRegion(null))
            assertNull("${distro.key}/${distro.androidAbi}", distro.resolveMirrorRegion("no-such-region"))
        }
    }

    @Test
    fun knownRegionResolves() {
        assertSame(MirrorRegions.archLinuxArm.first { it.id == "cn" }, ArchLinuxArm.resolveMirrorRegion("cn"))
        assertSame(MirrorRegions.debian.first { it.id == "cn" }, DebianSidAarch64.resolveMirrorRegion("cn"))
        assertSame(MirrorRegions.ubuntuPorts.first { it.id == "cn" }, Ubuntu2404Aarch64.resolveMirrorRegion("cn"))
        assertSame(MirrorRegions.voidLinux.first { it.id == "cn" }, VoidLinuxAarch64.resolveMirrorRegion("cn"))
        assertSame(MirrorRegions.manjaroArm.first { it.id == "at" }, ManjaroArm.resolveMirrorRegion("at"))
    }

    @Test
    fun pacmanFamiliesRenderServerLines() {
        val region = MirrorRegion("test", "Test", listOf("https://a.example", "https://b.example"))
        assertEquals(
            "Server = https://a.example/\$arch/\$repo\nServer = https://b.example/\$arch/\$repo",
            ArchLinuxArm.mirrorConfig(region),
        )
        assertEquals(
            "Server = https://a.example/\$repo/os/\$arch\nServer = https://b.example/\$repo/os/\$arch",
            ArchLinuxX86_64.mirrorConfig(region),
        )
        assertEquals(
            "Server = https://a.example/\$repo/\$arch\nServer = https://b.example/\$repo/\$arch",
            ManjaroArm.mirrorConfig(region),
        )
        // The arm-testing channel lives in the bases, so no preset leaves it.
        for (preset in MirrorRegions.manjaroArm) {
            for (line in ManjaroArm.mirrorConfig(preset).lineSequence()) {
                assertTrue(line, line.contains("/arm-testing/\$repo/\$arch"))
            }
        }
    }

    @Test
    fun aptUsesTheFirstBase() {
        val region = MirrorRegion("test", "Test", listOf("https://a.example/debian", "https://b.example/debian"))
        assertEquals("https://a.example/debian", DebianSidAarch64.mirrorConfig(region))
        assertEquals("https://a.example/debian", Ubuntu2404Aarch64.mirrorConfig(region))
    }

    @Test
    fun voidRendersOneRepositoryLinePerMirror() {
        val region = MirrorRegion("test", "Test", listOf("https://a.example/void", "https://b.example/void"))
        assertEquals(
            listOf("https://a.example/void/current/aarch64", "https://b.example/void/current/aarch64"),
            VoidLinuxAarch64.mirrorConfig(region),
        )
        assertEquals(
            listOf("https://a.example/void/current", "https://b.example/void/current"),
            VoidLinuxX86_64.mirrorConfig(region),
        )
        val proxy = MirrorProxy("http://127.0.0.1:8080/proxy/")
        assertEquals(
            "repository=http://127.0.0.1:8080/proxy/https/a.example/void/current\n" +
                "repository=http://127.0.0.1:8080/proxy/https/b.example/void/current",
            VoidCommon.repositoryConf(VoidLinuxX86_64.mirrorConfig(region), proxy),
        )
    }

    @Test
    fun presetsAreWellFormed() {
        for ((name, regions) in listOf(
            "archLinuxArm" to MirrorRegions.archLinuxArm,
            "archLinux" to MirrorRegions.archLinux,
            "manjaroArm" to MirrorRegions.manjaroArm,
            "debian" to MirrorRegions.debian,
            "ubuntuPorts" to MirrorRegions.ubuntuPorts,
            "ubuntuArchive" to MirrorRegions.ubuntuArchive,
            "voidLinux" to MirrorRegions.voidLinux,
        )) {
            assertTrue("$name has no presets", regions.isNotEmpty())
            assertEquals("$name has duplicate ids", regions.size, regions.map { it.id }.toSet().size)
            for (region in regions) {
                assertTrue("$name/${region.id}: bad id", region.id.matches(Regex("[a-z]+")))
                assertTrue("$name/${region.id} has a blank label", region.label.isNotBlank())
                assertTrue("$name/${region.id} has no servers", region.servers.isNotEmpty())
                for (server in region.servers) {
                    assertTrue("$name/${region.id}: bad server $server", server.matches(Regex("https?://\\S+")))
                    assertTrue("$name/${region.id}: trailing slash in $server", !server.endsWith("/"))
                }
            }
        }
        // apt reads one URI per source; a second entry would only mislead.
        for (r in MirrorRegions.debian + MirrorRegions.ubuntuPorts + MirrorRegions.ubuntuArchive) {
            assertEquals(r.id, 1, r.servers.size)
        }
    }

    @Test
    fun everyDistroOffersPresetsAndNamesItsConfigFile() {
        for (distro in DistroRegistry.all) {
            val name = "${distro.key}/${distro.androidAbi}"
            assertTrue("$name offers no mirror presets", distro.mirrorRegions.isNotEmpty())
            assertNotNull("$name names no mirror config file", distro.mirrorConfigFile)
        }
    }
}
