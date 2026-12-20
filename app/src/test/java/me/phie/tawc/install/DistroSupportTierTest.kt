package me.phie.tawc.install

import me.phie.tawc.install.distro.DistroRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The support tier (`Distro.supported`: the install form's main list
 * vs "Other distros") is a decision, so a change to it should be a
 * visible test change. Arch x86_64 and the x86_64 flavours of Debian
 * and Ubuntu are there for the emulator.
 */
class DistroSupportTierTest {
    private fun tier(supported: Boolean): Set<Pair<String, String>> =
        DistroRegistry.all.filter { it.supported == supported }.map { it.key to it.androidAbi }.toSet()

    @Test
    fun `supported are ALARM, Debian sid and Ubuntu 24_04`() {
        assertEquals(
            setOf(
                "arch" to "arm64-v8a",
                "arch" to "x86_64",
                "debian-sid" to "arm64-v8a",
                "debian-sid" to "x86_64",
                "ubuntu" to "arm64-v8a",
                "ubuntu" to "x86_64",
            ),
            tier(supported = true),
        )
    }

    @Test
    fun `manjaro and void ship as dev-only`() {
        assertEquals(
            setOf("manjaro" to "arm64-v8a", "void" to "arm64-v8a", "void" to "x86_64"),
            tier(supported = false),
        )
    }

    @Test
    fun `ubuntu uses the apt family app scripts`() {
        for (d in DistroRegistry.all.filter { it.key == Installation.DISTRO_UBUNTU }) {
            assertEquals("debian", d.appFamily)
        }
    }
}
