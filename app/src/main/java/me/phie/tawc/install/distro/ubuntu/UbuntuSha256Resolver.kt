package me.phie.tawc.install.distro.ubuntu

import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.SignatureVerifier
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Resolve the newest `ubuntu-base` 24.04 tarball for an Ubuntu
 * architecture: fetch `SHA256SUMS` from [RELEASE_DIR], verify its
 * detached PGP signature `SHA256SUMS.gpg` against the key in the APK
 * ([UbuntuReleaseKeys]), and only then read the newest matching line.
 * One manifest covers every point release and architecture, so a new
 * point release needs no APK change.
 *
 * Fails closed: an unfetchable or bad signature, a signature by any
 * other key or over a non-SHA-2 hash, no entry for the architecture, or
 * a newest entry older than [MIN_POINT_RELEASE] all throw before
 * anything is downloaded. See notes/installation.md "Bootstrap
 * integrity".
 */
internal object UbuntuSha256Resolver {

    const val RELEASE_DIR = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"

    /**
     * Newest point release when this APK was built. A manifest whose
     * newest entry is older is a genuinely signed but stale one (a
     * rollback to an image with known holes), so it is refused.
     */
    const val MIN_POINT_RELEASE = "24.04.5"

    data class Resolved(val downloadUrl: String, val filename: String, val sha256Hex: String)

    /** Network half: fetch the manifest and its signature, then [resolveFromManifest]. */
    fun resolveLatest(
        ubuntuArch: String,
        mirrorProxy: MirrorProxy? = null,
        log: (String) -> Unit = {},
    ): Resolved {
        val sumsUrl = "$RELEASE_DIR/SHA256SUMS"
        // Raw bytes: the signature covers the file verbatim.
        val manifestBytes = downloadBytes(mirrorProxy?.wrap(sumsUrl) ?: sumsUrl)
        val sigUrl = "$RELEASE_DIR/SHA256SUMS.gpg"
        val sigBytes = try {
            downloadBytes(mirrorProxy?.wrap(sigUrl) ?: sigUrl)
        } catch (e: IOException) {
            throw IOException(
                "Ubuntu SHA256SUMS.gpg could not be fetched from $sigUrl (${e.message}). " +
                    "Refusing to trust an unsigned SHA256SUMS.",
                e,
            )
        }
        return resolveFromManifest(ubuntuArch, manifestBytes, sigBytes, log)
    }

    /**
     * Authenticate [manifestBytes] with [signatureBytes] first, then
     * pick the entry. Split out so the whole trust sequence is testable
     * against the real upstream vectors without network access.
     */
    internal fun resolveFromManifest(
        ubuntuArch: String,
        manifestBytes: ByteArray,
        signatureBytes: ByteArray,
        log: (String) -> Unit = {},
    ): Resolved {
        val keys = UbuntuReleaseKeys.CDIMAGE_SIGNING_KEY.byteInputStream(Charsets.US_ASCII).use {
            SignatureVerifier.parseKeyRing(it, "UbuntuReleaseKeys")
        }
        SignatureVerifier.verifyDetached(
            keys = keys,
            signatureBytes = signatureBytes,
            keyLabel = "UbuntuReleaseKeys",
            what = "Ubuntu SHA256SUMS",
            requireSha2 = true,
        ) { manifestBytes.inputStream() }
        log("ubuntu: SHA256SUMS signature verified (key ${UbuntuReleaseKeys.FINGERPRINT})")
        return selectNewest(String(manifestBytes, Charsets.UTF_8), ubuntuArch)
    }

    /**
     * The newest 24.04.x entry for [ubuntuArch] in an **already
     * authenticated** [manifest], by numeric point release (not line
     * order: `24.04.10` beats `24.04.9`). Separate so the rules are
     * testable on synthetic manifests no real signature exists for.
     */
    internal fun selectNewest(manifest: String, ubuntuArch: String): Resolved {
        // <64 hex> *ubuntu-base-24.04.5-base-arm64.tar.gz
        val pattern = Regex(
            """^([0-9a-f]{64}) \*(ubuntu-base-(24\.04(?:\.\d+)?)-base-${Regex.escape(ubuntuArch)}\.tar\.gz)$""",
        )
        val best = manifest.lineSequence()
            .mapNotNull { pattern.find(it.trim()) }
            .maxWithOrNull(compareBy(VERSION_ORDER) { pointRelease(it.groupValues[3]) })
            ?: throw IOException(
                "Ubuntu SHA256SUMS has no ubuntu-base-24.04*-base-$ubuntuArch.tar.gz entry; " +
                    "manifest start: " + manifest.lineSequence().take(3).joinToString(" / "),
            )
        val version = best.groupValues[3]
        if (VERSION_ORDER.compare(pointRelease(version), pointRelease(MIN_POINT_RELEASE)) < 0) {
            throw IOException(
                "Ubuntu SHA256SUMS offers at most $version, older than $MIN_POINT_RELEASE; " +
                    "refusing a possible rollback to a stale image.",
            )
        }
        return Resolved(
            downloadUrl = "$RELEASE_DIR/${best.groupValues[2]}",
            filename = best.groupValues[2],
            sha256Hex = best.groupValues[1],
        )
    }

    /** `24.04.5` -> `[24, 4, 5]`. */
    private fun pointRelease(version: String): List<Int> = version.split('.').map(String::toInt)

    /** Component-wise, the shorter side zero-padded (`24.04` == `24.04.0`). */
    private val VERSION_ORDER = Comparator<List<Int>> { a, b ->
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = (a.getOrNull(i) ?: 0) - (b.getOrNull(i) ?: 0)
            if (diff != 0) return@Comparator diff
        }
        0
    }

    private fun downloadBytes(url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "tawc-installer")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("GET $url returned HTTP $code")
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
