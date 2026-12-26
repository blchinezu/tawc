package me.phie.tawc.install

import java.io.File

/**
 * Debian and Ubuntu are installed without manual pages, not even their
 * folders (`AptCommon`'s path-exclude). update-alternatives fails when it
 * can't put a link in there, and with it the install of Java and others.
 * Checked at every spawn, so installs from before get them too.
 */
internal object ManDirs {
    fun apply(rootfs: File) {
        if (!File(rootfs, "etc/dpkg").isDirectory) return
        for (n in 1..8) File(rootfs, "usr/share/man/man$n").mkdirs()
    }
}
