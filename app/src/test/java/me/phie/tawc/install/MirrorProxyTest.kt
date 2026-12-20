package me.phie.tawc.install

import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.distro.MirrorRegions
import me.phie.tawc.install.distro.arch.ArchLinuxArm
import me.phie.tawc.install.distro.voidlinux.VoidCommon
import me.phie.tawc.install.distro.voidlinux.VoidLinuxAarch64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [MirrorProxy.detect] reads the dev cache proxy back out of a mirror
 * config an install wrote, so a Settings mirror pick on a proxied
 * install stays proxied.
 */
class MirrorProxyTest {
    private val proxy = MirrorProxy("http://127.0.0.1:8080/proxy")

    @Test
    fun detectFindsTheProxyInEveryFamilysConfig() {
        val pacman = "Server = " + proxy.wrap("https://fl.us.mirror.archlinuxarm.org/\$arch/\$repo") +
            "\nServer = " + proxy.wrap("http://mirror.archlinuxarm.org/\$arch/\$repo")
        val apt = "Types: deb\nURIs: " + proxy.wrap("http://deb.debian.org/debian") + "\nSuites: sid\n"
        val xbps = VoidCommon.repositoryConf(VoidLinuxAarch64.mirrorConfig(null), proxy)
        for (config in listOf(pacman, apt, xbps)) {
            assertEquals(config, proxy.base, MirrorProxy.detect(config)?.base)
        }
    }

    @Test
    fun detectIgnoresUnproxiedConfigs() {
        assertNull(MirrorProxy.detect(ArchLinuxArm.mirrorConfig(null)))
        assertNull(MirrorProxy.detect("Types: deb\nURIs: http://deb.debian.org/debian\nSuites: sid\n"))
        assertNull(MirrorProxy.detect(VoidCommon.repositoryConf(VoidLinuxAarch64.mirrorConfig(null), null)))
        assertNull(MirrorProxy.detect(""))
        for (distro in DistroRegistry.all) {
            for (region in distro.mirrorRegions) {
                for (server in region.servers) assertNull(server, MirrorProxy.detect("URIs: $server"))
            }
        }
        for (server in MirrorRegions.archLinuxArm.flatMap { it.servers }) {
            assertNull(server, MirrorProxy.detect(ArchLinuxArm.mirrorConfig(null) + "\nServer = $server/\$arch/\$repo"))
        }
    }

    @Test
    fun aDetectedProxyWrapsLikeTheOriginal() {
        val detected = MirrorProxy.detect("URIs: " + proxy.wrap("https://ports.ubuntu.com/ubuntu-ports"))!!
        val url = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports"
        assertEquals(proxy.wrap(url), detected.wrap(url))
    }
}
