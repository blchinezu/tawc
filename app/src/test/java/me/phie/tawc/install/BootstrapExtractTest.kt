package me.phie.tawc.install

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** What the extractor leaves out, and what the cache keeps of a download. */
class BootstrapExtractTest {
    private val dir: File = Files.createTempDirectory("extract").toFile()
    private val unneeded = listOf("/boot", "/usr/share/man", "/usr/lib/libgo.so*", "/usr/lib/libc.a")

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun tar(build: TarArchiveOutputStream.() -> Unit): TarArchiveInputStream {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use(build)
        return TarArchiveInputStream(bytes.toByteArray().inputStream())
    }

    private fun TarArchiveOutputStream.file(name: String) {
        putArchiveEntry(TarArchiveEntry(name).apply { size = 1 })
        write(byteArrayOf(1))
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.hardLink(name: String, to: String) {
        putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_LINK).apply { linkName = to })
        closeArchiveEntry()
    }

    private fun extract(tin: TarArchiveInputStream) = ProotArchiveExtractor.extractEntries(
        { tin.nextEntry }, tin, dir.path, null, {}, fs = NioFsOps, unneeded = unneeded,
    )

    @Test
    fun leavesOutWhatIsUnneeded() {
        extract(
            tar {
                putArchiveEntry(TarArchiveEntry("./boot/"))
                closeArchiveEntry()
                file("./boot/Image")
                file("./bootstrap")
                file("usr/share/man/man1/ls.1")
                hardLink("usr/share/man/man1/dir.1", "usr/share/man/man1/ls.1")
                file("usr/share/manual")
                file("usr/lib/libgo.so.23")
                file("usr/lib/libgomp.so.1")
                file("usr/lib/gcc/libc.a")
                file("usr/lib/libc.a")
            },
        )
        val files = dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.toSortedSet()
        assertEquals(
            sortedSetOf("bootstrap", "usr/share/manual", "usr/lib/libgomp.so.1", "usr/lib/gcc/libc.a"),
            files,
        )
        assertFalse(File(dir, "boot").exists())
        assertFalse(File(dir, "usr/share/man").exists())
    }

    @Test
    fun aLinkToALeftOutFileFails() {
        try {
            extract(
                tar {
                    file("boot/Image")
                    hardLink("usr/lib/image", "boot/Image")
                },
            )
            fail("a link to nothing passed")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("left out"))
        }
    }

    @Test
    fun aBrokenDownloadStaysForAWeek() {
        val week = 7L * 24 * 60 * 60 * 1000
        val names = listOf("", ".part", ".part.id").map { "bootstrap-arch-aarch64.tar.gz$it" }
        for (n in names) File(dir, n).writeText("x")
        File(dir, "bootstrap-arch-aarch64.tar.fifo").writeText("x")
        val cache = BootstrapCache(dir)
        assertEquals(1, cache.sweepStale())
        assertEquals(names.toSet(), dir.list()!!.toSet())
        assertEquals(3, cache.sweepStale(System.currentTimeMillis() + week + 60_000))
    }
}
