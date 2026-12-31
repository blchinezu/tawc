package me.phie.tawc.install.distro.ubuntu

import me.phie.tawc.install.BootstrapFormat
import me.phie.tawc.install.BootstrapVerification
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.distro.BootstrapFlavor
import me.phie.tawc.install.distro.Distro
import me.phie.tawc.install.distro.DistroBootstrap
import me.phie.tawc.install.distro.MirrorRegion
import me.phie.tawc.install.distro.MirrorRegions
import me.phie.tawc.install.distro.TarballBootstrap
import me.phie.tawc.install.distro.apt.AptCommon

/**
 * Ubuntu 24.04 LTS (noble), a thin apt-family object over [AptCommon].
 * The bootstrap is the `ubuntu-base` tarball from cdimage, resolved
 * through its signed `SHA256SUMS` ([UbuntuSha256Resolver]).
 *
 * - arm64 is a ports architecture: its archive is
 *   `ports.ubuntu.com/ubuntu-ports`; `archive.ubuntu.com` has no arm64.
 * - The image's own `ubuntu.sources` goes (it names the archive host),
 *   so apt reads only TAWC's source.
 * - `systemd-standalone-*` (base packages) are universe-only in noble,
 *   hence `main universe`.
 * - `snapd` is pinned out ([blockedPackages]).
 */
internal sealed class Ubuntu2404(
    override val linuxArch: String,
    override val androidAbi: String,
    /** Ubuntu architecture name in the tarball filename. */
    private val ubuntuArch: String,
    /** Default archive root; a mirror preset replaces it. */
    private val repoUrl: String,
    final override val mirrorRegions: List<MirrorRegion>,
) : Distro {
    final override val key: String = Installation.DISTRO_UBUNTU
    final override val displayName: String = "Ubuntu 24.04 LTS"
    final override val supported: Boolean = true
    final override val about: Int = me.phie.tawc.R.string.setup_about_ubuntu
    final override val defaultLabel: String = "Ubuntu"
    final override val cacheKey: String = "$key-$linuxArch"

    final override val bootstrap: TarballBootstrap = TarballBootstrap(
        url = "${UbuntuSha256Resolver.RELEASE_DIR}/",
        format = BootstrapFormat.GZIP,
        stripPrefix = null,
        verification = BootstrapVerification.ResolvedAtInstallTime,
    )

    final override fun resolveBootstrap(
        log: (String) -> Unit,
        mirrorProxy: MirrorProxy?,
        flavor: BootstrapFlavor,
    ): DistroBootstrap {
        require(flavor == BootstrapFlavor.TARBALL) { "ubuntu has only the tarball flavor" }
        log("ubuntu: resolving latest $ubuntuArch base tarball via SHA256SUMS")
        val r = UbuntuSha256Resolver.resolveLatest(ubuntuArch, mirrorProxy, log)
        log("ubuntu: latest=${r.filename} sha256=${r.sha256Hex}")
        return TarballBootstrap(
            url = r.downloadUrl,
            format = BootstrapFormat.GZIP,
            // ubuntu-base is rooted at `./`.
            stripPrefix = null,
            verification = BootstrapVerification.Sha256(r.sha256Hex),
        )
    }

    /** All in noble main, except `systemd-standalone-*` (universe). */
    final override val basePackages: List<String> = AptCommon.DEFAULT_BASE_PACKAGES

    /**
     * `snapd`'s postinst runs `setcap`, which needs `CAP_SETFCAP`; tawcroot
     * is fake root. The failure leaves dpkg half-configured, so every later
     * apt run fails, and snaps need systemd and loop mounts anyway. The
     * pin also makes Ubuntu's snap stub packages (`firefox`,
     * `chromium-browser`, which pre-depend on snapd) fail up front.
     */
    internal val blockedPackages: List<String> = listOf("snapd")

    final override fun configure(
        method: InstallationMethod,
        rootfs: String,
        mirrorProxy: MirrorProxy?,
        log: (String) -> Unit,
    ) = AptCommon.configure(
        method = method,
        rootfs = rootfs,
        suites = SUITES,
        components = COMPONENTS,
        repoUrl = repoUrl,
        signedBy = ARCHIVE_KEYRING,
        distroSources = "ubuntu.sources",
        mirrorProxy = mirrorProxy,
        log = log,
        blockedPackages = blockedPackages,
    )

    final override val mirrorConfigFile: String = AptCommon.SOURCES_FILE

    /** Archive root for [region]; null is the default. */
    internal fun mirrorConfig(region: MirrorRegion?): String = region?.servers?.first() ?: repoUrl

    final override fun configureMirrors(
        method: InstallationMethod,
        rootfs: String,
        mirrorRegion: String?,
        mirrorProxy: MirrorProxy?,
        log: (String) -> Unit,
    ) = AptCommon.configureMirrors(
        method = method,
        rootfs = rootfs,
        repoUrl = mirrorConfig(resolveMirrorRegion(mirrorRegion)),
        suites = SUITES,
        components = COMPONENTS,
        signedBy = ARCHIVE_KEYRING,
        mirrorProxy = mirrorProxy,
        log = log,
    )

    final override fun initPackageManager(method: InstallationMethod, rootfs: String, log: (String) -> Unit) =
        AptCommon.initPackageManager(method, rootfs, log)

    final override fun installBasePackages(method: InstallationMethod, rootfs: String, log: (String) -> Unit) =
        AptCommon.installBasePackages(method, rootfs, basePackages, log)

    final override val upgradeCommand: String = AptCommon.UPGRADE_COMMAND

    /** The Debian scripts of Install apps; the few that differ check the os-release id. */
    final override val appFamily: String = "debian"

    companion object {
        /** Release, updates and security pockets; no backports. */
        internal val SUITES = listOf("noble", "noble-updates", "noble-security")
        internal val COMPONENTS = listOf("main", "universe")

        /** From `ubuntu-keyring` in the image; apt checks every package against it. */
        private const val ARCHIVE_KEYRING = "/usr/share/keyrings/ubuntu-archive-keyring.gpg"
    }
}

internal object Ubuntu2404X86_64 : Ubuntu2404(
    linuxArch = "x86_64",
    androidAbi = "x86_64",
    ubuntuArch = "amd64",
    repoUrl = "http://archive.ubuntu.com/ubuntu",
    mirrorRegions = MirrorRegions.ubuntuArchive,
)

internal object Ubuntu2404Aarch64 : Ubuntu2404(
    linuxArch = "aarch64",
    androidAbi = "arm64-v8a",
    ubuntuArch = "arm64",
    repoUrl = "http://ports.ubuntu.com/ubuntu-ports",
    mirrorRegions = MirrorRegions.ubuntuPorts,
)
