package me.phie.tawc.install.distro

/**
 * One package-mirror preset the Settings distro card offers.
 *
 * [servers] are mirror bases in priority order; the distro appends its
 * repository path (`/$arch/$repo` for ALARM, `/current/<arch>` for
 * Void, ...). pacman and xbps walk the list and fall through on a 404;
 * apt takes one URI per source, so apt distros use the first entry.
 *
 * [id] is persisted (`Installation.mirrorRegion`), so it is frozen:
 * relabel freely, never rename.
 */
data class MirrorRegion(
    val id: String,
    val label: String,
    val servers: List<String>,
)

/** [MirrorRegion.id] of the China presets; picking one also shows the CJK font hint. */
internal const val CHINA_MIRROR_REGION_ID = "cn"

/**
 * Built-in presets, one table per repository layout and architecture
 * (a host that carries ALARM rarely carries Arch x86_64 or Ubuntu
 * ports). List only hosts checked to serve the matching tree
 * (`core.db`, `core/os/x86_64/core.db`, `*-repodata`,
 * `dists/<suite>/main/binary-<arch>/Release`); all of these were on
 * 2026-12-19. A dead first entry costs every user a round trip per
 * transaction. Package signatures are checked by the package manager
 * whatever the transport, so plain http hosts are fine.
 */
internal object MirrorRegions {

    val archLinuxArm: List<MirrorRegion> = listOf(
        MirrorRegion(
            CHINA_MIRROR_REGION_ID,
            "China",
            listOf(
                "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm",
                "https://mirrors.ustc.edu.cn/archlinuxarm",
                "https://mirror.sjtu.edu.cn/archlinuxarm",
                "https://mirrors.nju.edu.cn/archlinuxarm",
                "https://mirrors.bfsu.edu.cn/archlinuxarm",
                "https://mirror.iscas.ac.cn/archlinuxarm",
                "https://mirrors.cernet.edu.cn/archlinuxarm",
            ),
        ),
        MirrorRegion(
            "de",
            "Germany",
            listOf("http://de.mirror.archlinuxarm.org", "http://de3.mirror.archlinuxarm.org"),
        ),
        MirrorRegion("dk", "Denmark", listOf("http://dk.mirror.archlinuxarm.org")),
        MirrorRegion("fr", "France", listOf("http://fr.mirror.archlinuxarm.org")),
        MirrorRegion(
            "us",
            "United States",
            listOf("https://fl.us.mirror.archlinuxarm.org", "https://ca.us.mirror.archlinuxarm.org"),
        ),
        MirrorRegion("world", "Worldwide (geo redirector)", listOf("http://mirror.archlinuxarm.org")),
    )

    /** Arch Linux x86_64 (the emulator's stand-in for ALARM). */
    val archLinux: List<MirrorRegion> = listOf(
        MirrorRegion("ch", "Switzerland", listOf("https://mirror.init7.net/archlinux")),
        MirrorRegion(
            CHINA_MIRROR_REGION_ID,
            "China",
            listOf(
                "https://mirrors.tuna.tsinghua.edu.cn/archlinux",
                "https://mirrors.ustc.edu.cn/archlinux",
                "https://mirror.sjtu.edu.cn/archlinux",
                "https://mirrors.nju.edu.cn/archlinux",
                "https://mirrors.bfsu.edu.cn/archlinux",
                "https://mirrors.aliyun.com/archlinux",
            ),
        ),
        MirrorRegion("de", "Germany", listOf("https://ftp.halifax.rwth-aachen.de/archlinux")),
        MirrorRegion("nl", "Netherlands", listOf("https://mirror.leaseweb.com/archlinux")),
        MirrorRegion("us", "United States", listOf("https://mirror.rackspace.com/archlinux")),
        MirrorRegion("world", "Worldwide (geo redirector)", listOf("https://geo.mirror.pkgbuild.com")),
    )

    /** Manjaro ARM. The `arm-testing` channel is part of every base, so a pick can't leave it. */
    val manjaroArm: List<MirrorRegion> = listOf(
        MirrorRegion("at", "Austria", listOf("https://mirror.alwyzon.net/manjaro/arm-testing")),
        MirrorRegion("be", "Belgium", listOf("https://mirror.futureweb.be/manjaro/arm-testing")),
        MirrorRegion("dk", "Denmark", listOf("https://mirrors.dotsrc.org/manjaro/arm-testing")),
        MirrorRegion("tr", "Türkiye", listOf("https://ftp.linux.org.tr/manjaro/arm-testing")),
    )

    /** Debian archive roots (the deb822 `URIs:` value). */
    val debian: List<MirrorRegion> = listOf(
        MirrorRegion("ch", "Switzerland", listOf("https://mirror.init7.net/debian")),
        MirrorRegion(CHINA_MIRROR_REGION_ID, "China", listOf("https://mirrors.tuna.tsinghua.edu.cn/debian")),
        MirrorRegion("nl", "Netherlands", listOf("https://mirror.leaseweb.com/debian")),
        MirrorRegion("us", "United States", listOf("http://ftp.us.debian.org/debian")),
        MirrorRegion("world", "Worldwide", listOf("https://ftp.debian.org/debian")),
    )

    /** Ubuntu arm64, which lives on the ports archive (`.../ubuntu-ports`). */
    val ubuntuPorts: List<MirrorRegion> = listOf(
        MirrorRegion(CHINA_MIRROR_REGION_ID, "China", listOf("https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports")),
        MirrorRegion("nl", "Netherlands", listOf("https://mirror.leaseweb.com/ubuntu-ports")),
        MirrorRegion("world", "Worldwide", listOf("https://ports.ubuntu.com/ubuntu-ports")),
    )

    /** Ubuntu amd64 (emulator only): the main archive (`.../ubuntu`). */
    val ubuntuArchive: List<MirrorRegion> = listOf(
        MirrorRegion("ch", "Switzerland", listOf("https://mirror.init7.net/ubuntu")),
        MirrorRegion(CHINA_MIRROR_REGION_ID, "China", listOf("https://mirrors.tuna.tsinghua.edu.cn/ubuntu")),
        MirrorRegion("nl", "Netherlands", listOf("https://mirror.leaseweb.com/ubuntu")),
        MirrorRegion("world", "Worldwide", listOf("https://archive.ubuntu.com/ubuntu")),
    )

    /** Void mirror roots without `/current`; the distro appends the release path. */
    val voidLinux: List<MirrorRegion> = listOf(
        MirrorRegion(
            CHINA_MIRROR_REGION_ID,
            "China",
            listOf(
                "https://mirrors.tuna.tsinghua.edu.cn/voidlinux",
                "https://mirror.sjtu.edu.cn/voidlinux",
                "https://mirrors.nju.edu.cn/voidlinux",
                "https://mirrors.bfsu.edu.cn/voidlinux",
                "https://mirrors.cernet.edu.cn/voidlinux",
            ),
        ),
        MirrorRegion("world", "Worldwide", listOf("https://repo-default.voidlinux.org")),
    )
}
