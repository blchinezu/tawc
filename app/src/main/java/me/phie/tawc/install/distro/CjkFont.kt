package me.phie.tawc.install.distro

import me.phie.tawc.install.Installation
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Command that installs a CJK font in [distro], or null when we don't
 * know its package manager. Shown after a switch to a China mirror
 * preset: none of the base images ships a CJK font, so Chinese text
 * renders as boxes until one is installed.
 */
internal fun cjkFontCommand(distro: Distro): String? = when (distro.key) {
    Installation.DISTRO_ARCH, Installation.DISTRO_MANJARO -> "pacman -S noto-fonts-cjk"
    Installation.DISTRO_DEBIAN_SID, Installation.DISTRO_UBUNTU -> "apt-get install -y fonts-noto-cjk"
    Installation.DISTRO_VOID -> "xbps-install -S noto-fonts-cjk"
    else -> null
}

/** Noto Sans CJK as the apt and pacman packages install it (World fonts too). */
private val CJK_FONT_FILES = listOf(
    "usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    "usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc",
)

/** Whether [rootfs] already has a CJK font, so the hint can be skipped. */
internal fun hasCjkFont(rootfs: File): Boolean =
    CJK_FONT_FILES.any { Files.exists(File(rootfs, it).toPath(), LinkOption.NOFOLLOW_LINKS) }
