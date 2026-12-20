package me.phie.tawc.install.distro.ubuntu

import me.phie.tawc.install.SignatureVerifier
import me.phie.tawc.install.distro.apt.AptCommon
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * The Ubuntu bootstrap trust path against real upstream vectors:
 * `app/src/test/resources/ubuntu-base/SHA256SUMS` and its detached
 * `SHA256SUMS.gpg`, verbatim from
 * `cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/` (fetched
 * 2026-12-19; same bytes Lyornzen's fork captured 2026-10-01). The
 * signature is the whole trust story, so every way of breaking the
 * manifest or its signature must throw.
 */
class UbuntuSha256ResolverTest {

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/ubuntu-base/$name")) {
            "missing test resource ubuntu-base/$name"
        }.use { it.readBytes() }

    private val sums get() = resource("SHA256SUMS")
    private val sig get() = resource("SHA256SUMS.gpg")

    private fun ubuntuKeys() = UbuntuReleaseKeys.CDIMAGE_SIGNING_KEY.byteInputStream().use {
        SignatureVerifier.parseKeyRing(it, "UbuntuReleaseKeys")
    }

    @Test
    fun resolvesTheNewestArm64PointRelease() {
        val r = UbuntuSha256Resolver.resolveFromManifest("arm64", sums, sig)
        assertEquals("ubuntu-base-24.04.5-base-arm64.tar.gz", r.filename)
        assertEquals("a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2", r.sha256Hex)
        assertEquals("https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/${r.filename}", r.downloadUrl)
    }

    @Test
    fun resolvesAmd64Independently() {
        val r = UbuntuSha256Resolver.resolveFromManifest("amd64", sums, sig)
        assertEquals("ubuntu-base-24.04.5-base-amd64.tar.gz", r.filename)
        assertEquals("e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86", r.sha256Hex)
    }

    @Test
    fun tamperedManifestIsRejected() {
        val tampered = String(sums, Charsets.UTF_8)
            .replace("a91d5a93010193712d346d761372b7c9", "a91d5a93010193712d346d761372b7c8")
            .toByteArray()
        val e = assertThrows(IOException::class.java) {
            UbuntuSha256Resolver.resolveFromManifest("arm64", tampered, sig)
        }
        assertTrue(e.message!!, e.message!!.contains("signature verification FAILED"))
    }

    @Test
    fun garbageOrEmptySignatureIsRejected() {
        for (bad in listOf("not a signature".toByteArray(), ByteArray(0))) {
            assertThrows(IOException::class.java) {
                UbuntuSha256Resolver.resolveFromManifest("arm64", sums, bad)
            }
        }
    }

    /** A real signature, but the key in the ring is not the signer: fail closed. */
    @Test
    fun signatureCheckedAgainstAnotherKeyIsRejected() {
        val rawDir = sequenceOf("src/main/res/raw", "app/src/main/res/raw", "../app/src/main/res/raw")
            .map(::File).first { it.isDirectory }
        val archKeys = File(rawDir, "arch_signing_key.asc").inputStream().use {
            SignatureVerifier.parseKeyRing(it, "arch_signing_key")
        }
        val e = assertThrows(IOException::class.java) {
            SignatureVerifier.verifyDetached(archKeys, sig, "arch_signing_key", "test") { sums.inputStream() }
        }
        assertTrue(e.message!!, e.message!!.contains("not present"))
    }

    @Test
    fun bundledKeyIsThePublishedFingerprintAndSignedTheVector() {
        val fingerprints = with(SignatureVerifier) {
            ubuntuKeys().keyRings.asSequence().map { it.publicKey.fingerprintHex() }.toList()
        }
        assertEquals(listOf(UbuntuReleaseKeys.FINGERPRINT), fingerprints)
        val signature = SignatureVerifier.verifyDetached(
            ubuntuKeys(), sig, "UbuntuReleaseKeys", "test", requireSha2 = true,
        ) { sums.inputStream() }
        assertEquals("D94AA3F0EFE21092", java.lang.Long.toHexString(signature.keyID).uppercase())
        assertEquals(HashAlgorithmTags.SHA512, signature.hashAlgorithm)
    }

    /** Selection rules on synthetic manifests (no real signature exists for these). */
    @Test
    fun selectNewestUsesNumericOrderNotLineOrder() {
        val manifest = listOf(
            "1".repeat(64) + " *ubuntu-base-24.04.9-base-arm64.tar.gz",
            "2".repeat(64) + " *ubuntu-base-24.04.10-base-arm64.tar.gz",
            "3".repeat(64) + " *ubuntu-base-24.04.5-base-arm64.tar.gz",
        ).joinToString("\n")
        assertEquals("ubuntu-base-24.04.10-base-arm64.tar.gz", UbuntuSha256Resolver.selectNewest(manifest, "arm64").filename)
    }

    @Test
    fun selectNewestFiltersByArch() {
        val manifest = listOf(
            "1".repeat(64) + " *ubuntu-base-24.04.6-base-amd64.tar.gz",
            "2".repeat(64) + " *ubuntu-base-24.04.5-base-arm64.tar.gz",
            "3".repeat(64) + " *ubuntu-base-24.04.6-base-arm64.tar.gz.zsync",
        ).joinToString("\n")
        assertEquals("ubuntu-base-24.04.5-base-arm64.tar.gz", UbuntuSha256Resolver.selectNewest(manifest, "arm64").filename)
        assertEquals("ubuntu-base-24.04.6-base-amd64.tar.gz", UbuntuSha256Resolver.selectNewest(manifest, "amd64").filename)
        assertThrows(IOException::class.java) {
            UbuntuSha256Resolver.selectNewest(String(sums, Charsets.UTF_8), "mips64el")
        }
    }

    /** A genuinely signed but older manifest is a rollback; refuse it. */
    @Test
    fun selectNewestRefusesAManifestOlderThanTheFloor() {
        val manifest = listOf(
            "1".repeat(64) + " *ubuntu-base-24.04.3-base-arm64.tar.gz",
            "2".repeat(64) + " *ubuntu-base-24.04.4-base-arm64.tar.gz",
        ).joinToString("\n")
        val e = assertThrows(IOException::class.java) { UbuntuSha256Resolver.selectNewest(manifest, "arm64") }
        assertTrue(e.message!!, e.message!!.contains(UbuntuSha256Resolver.MIN_POINT_RELEASE))
    }

    @Test
    fun snapdIsPinnedOut() {
        assertEquals(listOf("snapd"), Ubuntu2404Aarch64.blockedPackages)
        assertEquals(
            "Package: snapd\nPin: release *\nPin-Priority: -1",
            AptCommon.blockedPackagesBody(Ubuntu2404Aarch64.blockedPackages),
        )
    }
}
