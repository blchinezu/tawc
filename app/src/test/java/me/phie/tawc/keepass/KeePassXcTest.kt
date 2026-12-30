package me.phie.tawc.keepass

import me.phie.tawc.keepass.KeePassXc.Known
import me.phie.tawc.keepass.KeePassXc.Shows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeePassXcTest {
    @get:Rule val tmp = TemporaryFolder()

    /** As KeePassXC 2.7.6 and 2.8.0 wrote them. */
    private val twoDatabases = """
        [General]
        LastActiveDatabase=/db/alpha.kdbx
        LastDatabases=/db/beta two.kdbx, /db/alpha.kdbx
        LastKeyFiles=@Variant(\0\0\0\x1c\0\0\0\x1\0\0\0\"\0/\0\x64\0\x62\0/\0\x62\0\x65\0t\0\x61\0 \0t\0w\0o\0.\0k\0\x64\0\x62\0x\0\0\0\n\0\0\0\x1a\0/\0\x64\0\x62\0/\0\x62\0 \0k\0\x65\0y\0.\0\x62\0i\0n)

        [GUI]
        LastDatabases=/not/this.kdbx
    """.trimIndent()

    @Test fun remembersDatabasesWithTheirKeyFiles() {
        assertEquals(listOf(Known("/db/beta two.kdbx", "/db/b key.bin"), Known("/db/alpha.kdbx", "")), KeePassXc.databases(twoDatabases))
    }

    @Test fun oneDatabaseIsNoList() {
        assertEquals(listOf(Known("/root/home.kdbx", "")), KeePassXc.databases("[General]\nLastDatabases=/root/home.kdbx\nLastKeyFiles=@Variant(\\0\\0\\0\\x1c\\0\\0\\0\\0)\n"))
    }

    @Test fun nothingRemembered() {
        assertEquals(emptyList<Known>(), KeePassXc.databases(""))
        assertEquals(emptyList<Known>(), KeePassXc.databases("[General]\nLastDatabases=@Invalid()\nLastOpenedDatabases=\n"))
    }

    @Test fun openedOnesCountToo() {
        val text = "[General]\nLastDatabases=/a.kdbx\nLastOpenedDatabases=/a.kdbx, /b.kdbx\n"
        assertEquals(listOf("/a.kdbx", "/b.kdbx"), KeePassXc.databases(text).map { it.file })
    }

    @Test fun readsBothVersionsFilesNewestFirst() {
        val rootfs = tmp.newFolder("rootfs")
        fun state(path: String, text: String, at: Long) = File(rootfs, path).apply {
            parentFile!!.mkdirs()
            writeText(text)
            setLastModified(at)
        }
        state("root/.cache/keepassxc/keepassxc.ini", "[General]\nLastDatabases=/old.kdbx, /both.kdbx\n", 1_000_000)
        state("root/.local/state/keepassxc/keepassxc.ini", "[General]\nLastDatabases=/both.kdbx, /new.kdbx\n", 2_000_000)
        assertEquals(listOf("/both.kdbx", "/new.kdbx", "/old.kdbx"), KeePassXc.databases(rootfs).map { it.file })
        assertEquals(emptyList<Known>(), KeePassXc.databases(tmp.newFolder("empty")))
    }

    @Test fun qtStrings() {
        assertEquals(listOf("/a, b.kdbx", "/c.kdbx"), QtIni.strings("\"/a, b.kdbx\", /c.kdbx"))
        assertEquals(listOf("/q\"\\.kdbx"), QtIni.strings("\"/q\\\"\\\\.kdbx\""))
        // Qt 5 escapes what isn't ASCII, Qt 6 doesn't.
        assertEquals(listOf("/\u0219i \u00e9.kdbx"), QtIni.strings("/\\x219i \\xe9.kdbx"))
        assertEquals(listOf("/\u0219i.kdbx"), QtIni.strings("/\u0219i.kdbx"))
        assertEquals(listOf("@home"), QtIni.strings("@@home"))
        assertEquals(listOf(" x "), QtIni.strings("\" x \""))
    }

    @Test fun damagedKeyFilesAreLeftOut() {
        assertEquals(emptyMap<String, String>(), QtIni.stringMap("@Variant(\\0\\0\\0\\x1c\\0\\0\\0\\x5\\0\\0)"))
        assertEquals(emptyMap<String, String>(), QtIni.stringMap("@Variant(\\0\\0\\0\\n\\0\\0\\0\\0)"))
        assertEquals(emptyMap<String, String>(), QtIni.stringMap("nonsense"))
    }

    @Test fun titles() {
        assertEquals(Shows.LOCKED, KeePassXc.shows("alpha.kdbx [Locked] - KeePassXC"))
        assertEquals(Shows.LOCKED, KeePassXc.shows("alpha.kdbx [Gesperrt]* - KeePassXC"))
        assertEquals("a [b].kdbx", KeePassXc.lockedName("a [b].kdbx [Locked] - KeePassXC"))
        // The Khmer one has two blanks.
        assertEquals("x.kdbx", KeePassXc.lockedName("x.kdbx  [\u1794\u17b6\u1793\u1785\u17b6\u1780\u17cb\u179f\u17c4] - KeePassXC"))
        assertEquals(Shows.OTHER, KeePassXc.shows("Private* - KeePassXC"))
        assertEquals(Shows.OTHER, KeePassXc.shows("Passwords [Work] - KeePassXC"))
        assertEquals(Shows.OTHER, KeePassXc.shows("Settings"))
        assertEquals(Shows.NOTHING, KeePassXc.shows("KeePassXC"))
        for (word in KeePassXc.WORDS) assertEquals(word, Shows.LOCKED, KeePassXc.shows("a.kdbx [$word] - KeePassXC"))
    }

    @Test fun itsCommand() {
        assertTrue(KeePassXc.runs("keepassxc %f"))
        assertTrue(KeePassXc.runs("/usr/bin/keepassxc"))
        assertTrue(KeePassXc.runs("env QT_SCALE_FACTOR=1 keepassxc %f"))
        assertFalse(KeePassXc.runs("keepassxc-cli ls"))
        assertFalse(KeePassXc.runs("xterm -e keepassxc"))
        assertFalse(KeePassXc.runs(""))
    }

    @Test fun lineBreaksCopiedAlong() {
        // The tool reads one line, so it can't tell for the others.
        fun typed(text: String, right: String): Pair<String, KeePassCheck.Fit> = KeePassCheck.typed(DatabaseLogin("/a.kdbx", "", text)) {
            when {
                it.password.any { c -> c == '\n' || c == '\r' } -> KeePassCheck.Fit.LINES
                it.password == right -> KeePassCheck.Fit.FITS
                else -> KeePassCheck.Fit.REFUSED
            }
        }.let { it.first.password to it.second }
        val long = "x".repeat(32_767)
        assertEquals(long to KeePassCheck.Fit.FITS, typed(long, long))
        assertEquals("pw" to KeePassCheck.Fit.FITS, typed("pw\r\n", "pw"))
        assertEquals("pw\n" to KeePassCheck.Fit.LINES, typed("pw\n", "pw\n"))
        assertEquals("p\nw" to KeePassCheck.Fit.LINES, typed("p\nw", "p\nw"))
        assertEquals("pw " to KeePassCheck.Fit.REFUSED, typed("pw ", "pw"))
        assertEquals("\n" to KeePassCheck.Fit.LINES, typed("\n", ""))
    }

    @Test fun checkQuotesAndKeepsThePasswordOut() {
        val command = KeePassCheck.command(DatabaseLogin("/db/al'pha.kdbx", "/db/b key", "s3cret"))
        assertTrue(command, command.endsWith("exec keepassxc-cli ls -q -k '/db/b key' '/db/al'\\''pha.kdbx'"))
        assertFalse(command.contains("s3cret"))
        assertTrue(KeePassCheck.command(DatabaseLogin("/a.kdbx", "/k", "")).endsWith("ls -q -k '/k' --no-password '/a.kdbx'"))
        val lines = KeePassCheck.command(DatabaseLogin("/a.kdbx", "/k", "one\ntwo"))
        assertEquals("[ -r '/a.kdbx' ] || exit 3; [ -r '/k' ] || exit 4; exit 6", lines)
        assertEquals(KeePassCheck.Fit.LINES, KeePassCheck.of(6))
        assertEquals(KeePassCheck.Fit.REFUSED, KeePassCheck.of(1))
        // Killed, or a shell that can't run it: no answer.
        assertEquals(KeePassCheck.Fit.UNKNOWN, KeePassCheck.of(137))
        assertEquals(KeePassCheck.Fit.UNKNOWN, KeePassCheck.of(127))
    }
}
