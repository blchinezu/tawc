package me.phie.tawc.install.distro.apt

import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.MirrorProxy
import me.phie.tawc.install.ShellDefaults
import java.io.IOException

internal object AptCommon {
    /** [me.phie.tawc.install.distro.Distro.upgradeCommand]. */
    const val UPGRADE_COMMAND = "apt update && apt full-upgrade"

    private val PATH_EXCLUDES: List<String> = listOf(
        "/usr/share/doc/*",
        "/usr/share/gtk-doc/*",
        "/usr/share/help/*",
        "/usr/share/info/*",
        "/usr/share/lintian/*",
        "/usr/share/locale/*",
        "/usr/share/man/*",
        "/usr/share/gir-1.0/*",
    )

    private val POST_EXTRACT_PURGE_PATHS: List<String> = listOf(
        "/usr/share/doc",
        "/usr/share/gtk-doc",
        "/usr/share/help",
        "/usr/share/info",
        "/usr/share/lintian",
        "/usr/share/locale",
        "/usr/share/man",
        "/usr/share/gir-1.0",
        "/var/cache/apt/archives",
        // Debian's image ships an InRelease since 2026-12-18, and the
        // extract gives it the install's time: apt then asks for a file
        // newer than that, gets "not modified", keeps the image's copy,
        // and stops once that one is a week old.
        "/var/lib/apt/lists",
    )

    // No hostname provider needed here: Debian's `hostname` package is
    // Essential, so debootstrap bases always ship /usr/bin/hostname
    // (arch/void get inetutils in their base lists for this).
    // ca-certificates: debootstrap bases ship without a trust store, so
    // every https client (git, curl, wget) fails until it's installed.
    // Pacman bases get it via pacman→curl→ca-certificates and void via
    // xbps's ca-certificates dependency, so only the apt family lists it.
    // systemd-standalone-*: dbus-daemon (and many other packages) depend on
    // `systemd | systemd-standalone-X | systemd-X`. Without a provider in the
    // install set apt picks the first alternative — full systemd — whose
    // postinst cannot run here: systemd ≥260 requires kernel ≥5.10 and hard-
    // fails with EUNATCH when statx() lacks STATX_MNT_ID (kernel <5.8, e.g.
    // 5.4 phone kernels). The rootfs is systemd-less by design anyway, so
    // seed the standalone providers to steer the resolver away from it.
    // file, xdg-utils: xdg-open, which apps call to open files and links;
    // it needs file for a file's type, else every file opens in the browser.
    // fonts-dejavu-core: a font, without which apps like foot exit.
    // pipewire*, wireplumber, libpulse0: TAWC's audio stack
    // (notes/audio.md). Recommends are off, so each is listed; libpulse0
    // is the client library apps like Firefox load at run time for sound.
    // libnotify4: Firefox loads it at run time to post notifications to
    // TAWC's notification service; dbus-x11 brings dbus-daemon for the
    // session bus that carries them (notes/notifications.md).
    val DEFAULT_BASE_PACKAGES: List<String> = listOf(
        "ca-certificates",
        "dbus-x11",
        "file",
        "fonts-dejavu-core",
        "libnotify4",
        "libpulse0",
        "libwayland-client0",
        "libwayland-server0",
        "pipewire",
        "pipewire-alsa",
        "pipewire-pulse",
        "systemd-standalone-sysusers",
        "systemd-standalone-tmpfiles",
        "wireplumber",
        "xdg-utils",
    )

    /** Rootfs-relative deb822 source TAWC owns ([configureMirrors] rewrites it). */
    const val SOURCES_FILE = "etc/apt/sources.list.d/tawc.sources"

    /** Rootfs-relative apt pin file for `blockedPackages`. */
    private const val BLOCKED_FILE = "etc/apt/preferences.d/00-tawc-blocked"

    /** The deb822 stanza [configure] and [configureMirrors] write. */
    fun sourcesBody(repoUrl: String, suites: List<String>, components: List<String>, signedBy: String): String =
        listOf(
            "Types: deb",
            "URIs: $repoUrl",
            "Suites: ${suites.joinToString(" ")}",
            "Components: ${components.joinToString(" ")}",
            "Signed-By: $signedBy",
        ).joinToString("\n")

    /**
     * apt preferences that make [packages] uninstallable
     * (`Pin-Priority: -1` from every origin): for packages whose
     * maintainer scripts can't run here and leave dpkg half-configured,
     * which breaks every later apt run (Ubuntu's `snapd`).
     */
    fun blockedPackagesBody(packages: List<String>): String =
        packages.joinToString("\n\n") { "Package: $it\nPin: release *\nPin-Priority: -1" }

    /**
     * @param distroSources the image's own file in `sources.list.d`
     *   (`debian.sources`, `ubuntu.sources`), removed so apt reads only
     *   [SOURCES_FILE].
     * @param blockedPackages see [blockedPackagesBody]; empty writes no pin file.
     */
    fun configure(
        method: InstallationMethod,
        rootfs: String,
        suites: List<String>,
        components: List<String>,
        repoUrl: String,
        signedBy: String,
        distroSources: String,
        mirrorProxy: MirrorProxy?,
        log: (String) -> Unit,
        blockedPackages: List<String> = emptyList(),
    ) {
        val effectiveRepoUrl = mirrorProxy?.wrap(repoUrl) ?: repoUrl
        val pathExcludeLines = PATH_EXCLUDES.joinToString("\n") { "path-exclude=$it" }
        val purgeList = POST_EXTRACT_PURGE_PATHS.joinToString(" ") { "\"\$ROOTFS$it\"" }
        val script = buildString {
            appendLine("set -eu")
            appendLine("ROOTFS='$rootfs'")
            appendLine("rm -f \"\$ROOTFS/etc/resolv.conf\"")
            appendLine("echo nameserver 8.8.8.8 > \"\$ROOTFS/etc/resolv.conf\"")
            appendLine("rm -f \"\$ROOTFS/etc/apt/sources.list\"")
            appendLine("mkdir -p \"\$ROOTFS/etc/apt/sources.list.d\" \"\$ROOTFS/etc/apt/apt.conf.d\" \"\$ROOTFS/etc/dpkg/dpkg.cfg.d\" \"\$ROOTFS/etc/profile.d\"")
            appendLine("cat > \"\$ROOTFS/$SOURCES_FILE\" <<'SRC_EOF'")
            appendLine(sourcesBody(effectiveRepoUrl, suites, components, signedBy))
            appendLine("SRC_EOF")
            appendLine("rm -f \"\$ROOTFS/etc/apt/sources.list.d/$distroSources\"")
            if (blockedPackages.isNotEmpty()) {
                appendLine("mkdir -p \"\$ROOTFS/etc/apt/preferences.d\"")
                appendLine("cat > \"\$ROOTFS/$BLOCKED_FILE\" <<'PREF_EOF'")
                appendLine("# TAWC: these packages can't work in this rootfs.")
                appendLine(blockedPackagesBody(blockedPackages))
                appendLine("PREF_EOF")
            }
            appendLine("cat > \"\$ROOTFS/etc/apt/apt.conf.d/90tawc\" <<'APT_EOF'")
            appendLine("APT::Install-Recommends \"0\";")
            appendLine("APT::Install-Suggests \"0\";")
            appendLine("APT::Sandbox::User \"root\";")
            appendLine("Acquire::Languages \"none\";")
            appendLine("Dpkg::Use-Pty \"0\";")
            appendLine("Binary::apt::APT::Keep-Downloaded-Packages \"0\";")
            appendLine("APT::Archives::MaxAge \"0\";")
            appendLine("APT::Update::Post-Invoke-Success { \"rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb || true\"; };")
            appendLine("DPkg::Post-Invoke { \"rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb || true\"; };")
            appendLine("APT_EOF")
            appendLine("cat > \"\$ROOTFS/etc/dpkg/dpkg.cfg.d/01-tawc-noextract\" <<'DPKG_EOF'")
            appendLine(pathExcludeLines)
            appendLine("DPKG_EOF")
            appendLine("cat > \"\$ROOTFS/etc/profile.d/tawc.sh\" <<'PROFILE_EOF'")
            appendLine("# TAWC apt-family rootfs defaults.")
            appendLine("case \":\${PATH:-}:\" in")
            appendLine("  *:/usr/games:*) ;;")
            appendLine("  *) PATH=\"\${PATH:+\$PATH:}/usr/games\" ;;")
            appendLine("esac")
            appendLine("export PATH")
            appendLine("PROFILE_EOF")
            append(ShellDefaults.configureScript())
            appendLine("rm -rf $purgeList")
            appendLine("mkdir -p \"\$ROOTFS/var/cache/apt/archives/partial\"")
            appendLine("echo OK")
        }
        val r = method.runOutside(script) { log("conf: $it") }
        if (!r.ok) {
            throw IOException("Configure failed:\n${r.output}")
        }
    }

    /**
     * Rewrite just [SOURCES_FILE] of an installed rootfs (the Settings
     * counterpart of [configure]). The temp file sits outside
     * `sources.list.d`, so a failed run leaves nothing apt would read.
     */
    fun configureMirrors(
        method: InstallationMethod,
        rootfs: String,
        repoUrl: String,
        suites: List<String>,
        components: List<String>,
        signedBy: String,
        mirrorProxy: MirrorProxy?,
        log: (String) -> Unit,
    ) {
        val script = buildString {
            appendLine("set -eu")
            appendLine("TMP='$rootfs/etc/apt/tawc.sources.tawc-new'")
            appendLine("cat > \"\$TMP\" <<'SRC_EOF'")
            appendLine(sourcesBody(mirrorProxy?.wrap(repoUrl) ?: repoUrl, suites, components, signedBy))
            appendLine("SRC_EOF")
            appendLine("mv -f \"\$TMP\" '$rootfs/$SOURCES_FILE'")
        }
        val r = method.runOutside(script) { log("conf: $it") }
        if (!r.ok) throw IOException("apt sources write failed (exit ${r.exitCode}):\n${r.output}")
    }

    /**
     * apt's package cache for the length of the base install; the Docker
     * image turns it off (`tawc_apt_cache` in `assets/apps/_lib/common.sh`,
     * which also removes this one should it ever be left behind).
     */
    private const val CACHE_DIR = "/tmp/tawc-apt.base"
    private const val CACHE_OPTS = "-o Dir::Cache::srcpkgcache=$CACHE_DIR/srcpkgcache.bin"

    fun initPackageManager(
        method: InstallationMethod,
        rootfs: String,
        log: (String) -> Unit,
    ) {
        val res = method.runInside(
            rootfs,
            """
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            export DEBIAN_FRONTEND=noninteractive
            set -e
            mkdir -p $CACHE_DIR
            apt-get $CACHE_OPTS update
            """.trimIndent(),
            onLine = filteringLog(log),
        )
        if (!res.ok) {
            throw IOException("apt-get update failed (exit=${res.exitCode})")
        }
    }

    fun installBasePackages(
        method: InstallationMethod,
        rootfs: String,
        packages: List<String>,
        log: (String) -> Unit,
    ) {
        val res = method.runInside(
            rootfs,
            """
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            export DEBIAN_FRONTEND=noninteractive
            trap 'rm -rf $CACHE_DIR' EXIT
            set -e
            apt-get $CACHE_OPTS -y dist-upgrade
            apt-get $CACHE_OPTS -y install --no-install-recommends ${packages.joinToString(" ")}
            apt-get clean
            rm -f /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*.deb
            """.trimIndent(),
            onLine = filteringLog(log),
        )
        if (!res.ok) {
            throw IOException("apt base-package install failed (exit=${res.exitCode})")
        }
    }

    private fun filteringLog(log: (String) -> Unit): (String) -> Unit = { line ->
        val trimmed = line.trim()
        val drop = trimmed.startsWith("Get:") ||
            trimmed.startsWith("Hit:") ||
            trimmed.startsWith("Ign:") ||
            trimmed.startsWith("Fetched ") ||
            trimmed.matches(Regex("""^\d+% \[.*"""))
        if (!drop) log("apt: $line")
    }
}
