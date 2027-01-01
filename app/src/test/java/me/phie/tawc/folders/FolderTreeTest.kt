package me.phie.tawc.folders

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.concurrent.thread

/** [FolderTree] against a server of its own, with a "program" that asks as tawcroot does and then works in `tree`. */
class FolderTreeTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var there: File
    private lateinit var base: File
    private lateinit var server: FakeSftpServer
    private val disk = JvmDisk()
    private val log = CopyOnWriteArrayList<String>()
    private val streams = Streams()
    private var skipped = 0L
    private lateinit var tree: FolderTree

    private class Streams : FolderStreams {
        val open = HashMap<String, FolderStream>()
        override fun open(stream: FolderStream): FolderStreams.Passed {
            val link = "/mnt/appfuse/${open.size}"
            open[link] = stream
            return FolderStreams.Passed(-1, link) {}
        }
    }

    /** In the app each of these would end TAWC. */
    private val uncaught = CopyOnWriteArrayList<Throwable>()

    @Before fun setUp() {
        Thread.setDefaultUncaughtExceptionHandler { _, t -> uncaught += t }
        there = tmp.newFolder("there")
        base = tmp.newFolder("base")
        File(base, "tree").mkdir()
        server = FakeSftpServer(there.toPath())
    }

    @After fun tearDown() {
        if (::tree.isInitialized) tree.stop()
        server.close()
        Thread.sleep(20)
        Thread.setDefaultUncaughtExceptionHandler(null)
        assertEquals(emptyList<Throwable>(), uncaught)
    }

    private fun now() = System.nanoTime() / 1_000_000 + skipped

    private fun mount(readOnly: Boolean = false, waitMs: Long = 3_000, pauseMs: Long = 30, cache: Long = 512 shl 20, start: Boolean = true, target: String = "", elsewhere: (Int, String) -> Boolean = { _, _ -> true }) {
        fun line(name: String) = FolderLine(name, ::now, { log += it }) { server.connect() }
        tree = FolderTree(
            base, there.path, readOnly, disk, line("main"), line("bulk"), streams,
            FolderTree.Settings(NOFOLLOW, ::now, log = { log += it }, waitMs = waitMs, pauseMs = pauseMs, cache = cache, tickMs = 50, target = target, elsewhere = elsewhere),
        )
        if (start) tree.start()
    }

    // ---- what a program does ----

    private fun here(path: String) = File(base, "tree/$path")
    private fun there(path: String) = File(there, path)
    private fun ask(op: Int, path: String, path2: String = "", flags: Int = 0, vararg args: Long) =
        tree.handle(op, flags, args.copyOf(4), path, path2)

    private fun ok(a: FolderTree.Answer): FolderTree.Answer = a.also { assertEquals("errno, $log", 0, it.rv) }

    private fun read(path: String): ByteArray {
        val a = ok(ask(FolderOp.OPEN, path, "", 0, 0))
        val s = a.pass?.let { streams.open[it.link]!! } ?: return here(path).readBytes()
        val b = ByteArray(s.size.toInt())
        var at = 0
        while (at < b.size) {
            val part = ByteArray(65_536)
            val n = s.read(at.toLong(), part.size, part)
            part.copyInto(b, at, 0, n)
            at += n
        }
        s.released()
        return b
    }

    private fun write(path: String, text: ByteArray, close: Boolean = true) {
        ok(ask(FolderOp.OPEN, path, "", 0, (O_WRONLY or O_CREAT or O_TRUNC).toLong(), 0x1B6))
        here(path).writeBytes(text)
        val h = here(path).path
        disk.openForWriting += h
        if (close) close(path)
    }

    private fun write(path: String, text: String) = write(path, text.toByteArray())

    private fun close(path: String) {
        disk.openForWriting -= here(path).path
        tree.closed(disk.watches[here(path).parent]!!, here(path).name)
    }

    private fun settle() {
        val until = System.currentTimeMillis() + 10_000
        while (tree.isBusy || tree.unsent().files > 0) {
            check(System.currentTimeMillis() < until) { "still busy: $log" }
            Thread.sleep(5)
        }
    }

    private fun look() {
        skipped += 60_000
        ok(ask(FolderOp.PREPARE, "x"))
    }

    private fun soon(f: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!f()) {
            check(System.currentTimeMillis() < until) { "never happened: ${names(there)} $log" }
            Thread.sleep(10)
        }
    }

    private fun changeThere(path: String, text: String, at: Long = 1_700_000_500) {
        there(path).writeText(text)
        Files.setLastModifiedTime(there(path).toPath(), FileTime.fromMillis(at * 1000))
    }

    private fun names(f: File) = f.list()!!.sorted()

    // ---- looking ----

    @Test fun listingTransfersNoContents() {
        there("sub").mkdir()
        changeThere("a", "hello")
        changeThere("sub/b", "x".repeat(1000))
        Files.setAttribute(there("a").toPath(), "unix:mode", 0x1ED)
        mount()
        ok(ask(FolderOp.PREPARE, "sub/b"))
        assertEquals(listOf("a", "sub"), names(here("")))
        assertEquals(5, here("a").length())
        assertEquals(1000, here("sub/b").length())
        assertEquals(1_700_000_500_000, here("a").lastModified())
        assertTrue(here("a").canExecute())
        assertEquals(0, server.given.get())
    }

    @Test fun contentsComeOnceAndAgainWhenTheyChange() {
        changeThere("a", "one")
        mount()
        assertEquals("one", String(read("a")))
        assertEquals("one", String(read("a")))
        assertEquals(3, server.given.get())
        changeThere("a", "two", 1_700_000_900)
        skipped += 60_000
        assertEquals("two", String(read("a")))
        assertEquals(6, server.given.get())
    }

    @Test fun aFileThatIsGoneThereIsGoneHere() {
        changeThere("a", "one")
        mount()
        there("a").delete()
        skipped += 60_000
        ok(ask(FolderOp.PREPARE, "a"))
        assertFalse(here("a").exists())
    }

    @Test fun largeFilesAreReadAsTheyAreNeeded() {
        val b = Random(1).nextBytes(20 shl 20)
        there("big").writeBytes(b)
        mount()
        val s = streams.open[ok(ask(FolderOp.OPEN, "big", "", 0, 0)).pass!!.link]!!
        val part = ByteArray(5000)
        assertEquals(5000, s.read(10_000_000, 5000, part))
        assertArrayEquals(b.copyOfRange(10_000_000, 10_005_000), part)
        assertEquals(0, s.read(b.size.toLong(), 5000, part))
        assertTrue("${server.given.get()}", server.given.get() < 1 shl 20)
        s.released()
        assertArrayEquals(b, read("big"))
    }

    @Test fun serversThatGiveLessThanAsked() {
        server.maxRead = 10_000
        val b = Random(2).nextBytes(3 shl 20)
        there("big").writeBytes(b)
        there("small").writeBytes(b.copyOf(900_000))
        mount()
        assertArrayEquals(b.copyOf(900_000), read("small"))
        assertArrayEquals(b, read("big"))
    }

    @Test fun manySmallFilesAreFetchedAhead() {
        for (i in 10..60) changeThere("f$i", "text $i")
        mount()
        for (i in 10..20) assertEquals("text $i", String(read("f$i")))
        val until = System.currentTimeMillis() + 5_000
        while (server.given.get() < 7 * 30 && System.currentTimeMillis() < until) Thread.sleep(5)
        assertTrue(server.given.get() >= 7 * 30)
        for (i in 10..60) assertEquals("text $i", String(read("f$i")))
        assertEquals(7 * 51, server.given.get())
    }

    @Test fun foldersThatCantBeListed() {
        there("x").mkdir()
        changeThere("x/known", "1")
        server.refuse = { type, path -> if (type == 11 && path.endsWith("/x")) 3 else null }
        mount()
        ok(ask(FolderOp.PREPARE, "x/known"))
        ok(ask(FolderOp.PREPARE, "x/other"))
        assertEquals("1", String(read("x/known")))
        assertFalse(here("x/other").exists())
    }

    @Test fun linksStayInside() {
        there("sub/deep").mkdirs()
        changeThere("a", "one")
        fun link(at: String, to: String) = Files.createSymbolicLink(there(at).toPath(), File(to).toPath())
        link("sub/in", "${there.path}/a")
        link("sub/up", "../a")
        link("out", "/etc/passwd")
        link("sub/out", "../../etc")
        mount()
        for (p in listOf("sub/in", "sub/up", "out", "sub/out")) ok(ask(FolderOp.PREPARE, p))
        assertEquals("one", String(read("sub/in")))
        assertEquals("../a", Files.readSymbolicLink(here("sub/in").toPath()).toString())
        assertFalse(here("out").exists())
        assertFalse(here("sub/out").exists())
        assertEquals("/etc/passwd", String(ok(ask(FolderOp.READLINK, "out")).data!!))
        // One level up, it has to lead somewhere else here.
        ok(ask(FolderOp.RENAME, "sub/in", "in"))
        assertEquals("a", Files.readSymbolicLink(here("in").toPath()).toString())
        assertEquals("one", String(read("in")))
    }

    // ---- changing ----

    @Test fun writesGoThere() {
        changeThere("old", "before")
        mount()
        write("new", "fresh")
        write("old", "after")
        settle()
        assertEquals("fresh", there("new").readText())
        assertEquals("after", there("old").readText())
        assertEquals(listOf("new", "old"), names(there))
        val got = server.given.get()
        assertEquals("after", String(read("old")))
        assertEquals("no transfer of what was just written", got, server.given.get())
    }

    @Test fun savingThroughATemporaryFile() {
        changeThere("doc", "1")
        Files.setAttribute(there("doc").toPath(), "unix:mode", 0x1A0)
        mount()
        for (i in 2..40) {
            write(".doc.tmp", "$i")
            ok(ask(FolderOp.CHMOD, ".doc.tmp", "", 0, 0x1A0))
            ok(ask(FolderOp.RENAME, ".doc.tmp", "doc"))
            assertEquals("$i", String(read("doc")))
            if (i % 10 == 0) settle() else Thread.sleep(i % 7L * 10)
        }
        settle()
        assertEquals("40", there("doc").readText())
        assertEquals(listOf("doc"), names(there))
        assertEquals(listOf("doc"), names(here("")))
        assertEquals(0x1A0, Files.getAttribute(there("doc").toPath(), "unix:mode") as Int and 0x1FF)
    }

    @Test fun renamingDeletingAndFolders() {
        there("d/e").mkdirs()
        changeThere("d/e/f", "1")
        changeThere("g", "2")
        mount()
        ok(ask(FolderOp.RENAME, "d/e", "moved"))
        assertEquals("1", String(read("moved/f")))
        ok(ask(FolderOp.MKDIR, "n", "", 0, 0x1ED))
        ok(ask(FolderOp.MKDIR, "n/m", "", 0, 0x1ED))
        write("n/m/x", "3")
        ok(ask(FolderOp.RENAME, "n/m/x", "n/y"))
        ok(ask(FolderOp.UNLINK, "g"))
        ok(ask(FolderOp.UNLINK, "n/m", "", 0x200))
        settle()
        assertEquals(listOf("d", "moved", "n"), names(there))
        assertEquals(listOf("y"), names(there("n")))
        assertEquals("3", there("n/y").readText())
        assertEquals(listOf("d", "moved", "n"), names(here("")))
    }

    @Test fun errorsAreTheKernels() {
        there("d/e").mkdirs()
        changeThere("f", "1")
        mount()
        fun errno(op: Int, path: String, path2: String = "", flags: Int = 0, vararg args: Long) = -ask(op, path, path2, flags, *args).rv
        assertEquals(Errno.EEXIST, errno(FolderOp.MKDIR, "d", "", 0, 0x1ED))
        assertEquals(Errno.ENOENT, errno(FolderOp.MKDIR, "no/d", "", 0, 0x1ED))
        assertEquals(Errno.ENOTEMPTY, errno(FolderOp.UNLINK, "d", "", 0x200))
        assertEquals(Errno.EISDIR, errno(FolderOp.UNLINK, "d"))
        assertEquals(Errno.ENOTDIR, errno(FolderOp.UNLINK, "f", "", 0x200))
        assertEquals(Errno.ENOENT, errno(FolderOp.UNLINK, "no"))
        assertEquals(Errno.ENOTEMPTY, errno(FolderOp.RENAME, "d/e", "d").let { if (it == Errno.EINVAL) Errno.ENOTEMPTY else it })
        assertEquals(Errno.EINVAL, errno(FolderOp.RENAME, "d", "d/e/x"))
        assertEquals(Errno.EEXIST, errno(FolderOp.RENAME, "f", "d", 1))
        assertEquals(Errno.ENOTDIR, errno(FolderOp.PREPARE, "f/x"))
        server.refuse = { type, _ -> if (type == 14) 3 else null }
        assertEquals(Errno.EACCES, errno(FolderOp.MKDIR, "d/new", "", 0, 0x1ED))
        assertFalse(here("d/new").exists())
    }

    @Test fun aRefusedChangeThatWasOnlySentComesBack() {
        for (i in 1..5) changeThere("f$i", "$i")
        mount()
        ok(ask(FolderOp.UNLINK, "f1"))
        server.refuse = { type, path -> if (type == 13 && path.endsWith("f3")) 3 else null }
        for (i in 2..5) ok(ask(FolderOp.UNLINK, "f$i"))
        settle()
        skipped += 60_000
        ok(ask(FolderOp.PREPARE, "f3"))
        assertEquals(listOf("f3"), names(here("")))
    }

    /** As git does with its index: replaced again while the last one is just getting there. */
    @Test fun aFileReplacedDuringItsUploadIsNotSomebodyElses() {
        mount()
        write("index", "1")
        settle()
        var said: FolderTree.Answer? = null
        write("lock2", "three".toByteArray(), close = false)
        server.before = { type, path ->
            if (type == 200 && path.endsWith("/index") && said == null) {
                server.before = { _, _ -> }
                thread { said = ask(FolderOp.RENAME, "lock2", "index") }
                Thread.sleep(150)
            }
        }
        write("lock", "22")
        ok(ask(FolderOp.RENAME, "lock", "index"))
        soon { said != null }
        ok(said!!)
        close("index")
        settle()
        assertEquals("three", there("index").readText())
        assertEquals(listOf("index"), names(there))
    }

    @Test fun changedOnBothSidesKeepsBoth() {
        changeThere("doc", "first")
        mount()
        assertEquals("first", String(read("doc")))
        ok(ask(FolderOp.OPEN, "doc", "", 0, O_WRONLY.toLong()))
        changeThere("doc", "theirs", 1_700_009_000)
        here("doc").writeText("mine")
        close("doc")
        settle()
        assertEquals("theirs", there("doc").readText())
        val other = names(there).single { it.startsWith("doc.conflict-") }
        assertEquals("mine", there(other).readText())
        skipped += 60_000
        assertEquals("theirs", String(read("doc")))
        assertEquals("mine", String(read(other)))
    }

    @Test fun readOnlyChangesNothing() {
        changeThere("a", "1")
        mount(readOnly = true)
        assertEquals(-Errno.EROFS, ask(FolderOp.UNLINK, "a").rv)
        assertEquals(-Errno.EROFS, ask(FolderOp.OPEN, "a", "", 0, O_WRONLY.toLong()).rv)
        assertEquals(-Errno.EROFS, ask(FolderOp.OPEN, "b", "", 0, (O_WRONLY or O_CREAT).toLong(), 0x1B6).rv)
        assertEquals("1", String(read("a")))
        assertEquals(listOf("a"), names(there))
    }

    @Test fun anotherOnesUploadIsNotShown() {
        changeThere(FolderTree.UPLOAD + "1-abc", "another device's")
        changeThere(FolderTree.UPLOAD + "0-abc", "from a TAWC that was ended")
        changeThere("a", "1")
        mount()
        assertEquals(listOf("a"), names(here("")))
        soon { names(there) == listOf(FolderTree.UPLOAD + "1-abc", "a") }
    }

    // ---- trouble ----

    @Test fun aCutLineComesBackByItself() {
        val b = Random(3).nextBytes(6 shl 20)
        mount()
        var cuts = 0
        write("big", b)
        while (tree.unsent().files > 0 || tree.isBusy) {
            if (cuts < 4 && server.taken.get() > cuts * (1 shl 20)) {
                server.cut()
                cuts++
            }
            Thread.sleep(3)
        }
        assertEquals(4, cuts)
        assertArrayEquals(b, there("big").readBytes())
        // The cut server may still have made one after the new connection deleted it.
        soon { look(); names(there) == listOf("big") }
        assertEquals("still usable", listOf("big"), names(here("")))
    }

    @Test fun nobodyWaitsForever() {
        changeThere("a", "1")
        mount(waitMs = 1_000)
        server.silent = true
        skipped += 60_000
        val t = System.currentTimeMillis()
        assertEquals(-Errno.ETIMEDOUT, ask(FolderOp.PREPARE, "a").rv)
        assertTrue(System.currentTimeMillis() - t < 6_000)
        server.silent = false
        server.cut()
        assertEquals(0, ask(FolderOp.PREPARE, "a").rv)
    }

    @Test fun programsWaitWhileItIsBeingMounted() {
        changeThere("a", "1")
        server.delayMs = 100
        mount(start = false)
        val t = kotlin.concurrent.thread { tree.start() }
        assertEquals("1", String(read("a")))
        t.join()
    }

    @Test fun whatIsNotAFolderCantBeMounted() {
        changeThere("a", "1")
        there = there("a")
        mount(start = false)
        assertEquals(Errno.ENOTDIR, runCatching { tree.start() }.exceptionOrNull().let { it as Failure }.errno)
        assertEquals(-Errno.ENOTCONN, ask(FolderOp.PREPARE, "a").rv)
    }

    // ---- the end ----

    @Test fun ejectWaitsForUploadsAndLeavesNothing() {
        val b = Random(4).nextBytes(3 shl 20)
        mount(pauseMs = 300)
        write("big", b)
        write("small", "1")
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 2_000))
        assertArrayEquals(b, there("big").readBytes())
        assertEquals("1", there("small").readText())
        assertEquals(listOf("tree"), names(base))
        assertEquals(emptyList<String>(), names(here("")))
        assertEquals(-Errno.ENOTCONN, ask(FolderOp.PREPARE, "small").rv)
    }

    @Test fun ejectRefusesWhileAFileIsOpen() {
        mount()
        write("doc", "1".toByteArray(), close = false)
        val t = System.currentTimeMillis()
        assertEquals(FolderTree.Ejected.IN_USE, tree.eject(anyway = false, waitMs = 20_000))
        assertTrue("said soon", System.currentTimeMillis() - t < 5_000)
        close("doc")
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 2_000))
        assertEquals("1", there("doc").readText())
    }

    @Test fun ejectInTheMiddleOfEverything() {
        repeat(40) { i -> there("d$i/sub$i").mkdirs(); changeThere("d$i/f", "text $i"); changeThere("d$i/g", "more $i") }
        mount()
        ask(FolderOp.PREPARE, "d0")
        for (i in 0..5) here("d$i").let { ask(FolderOp.PREPARE, "d$i/x") }
        server.delayMs = 40
        for (i in 6..12) ask(FolderOp.WATCH, "d$i")
        val programs = (20..26).map { i -> thread { repeat(50) { ask(FolderOp.OPEN, "d$i/f", "", 0, 0); ask(FolderOp.PREPARE, "d${i + 7}/x") } } }
        Thread.sleep(100)
        val seen = thread {
            // A file manager that shows it looks whether it is still there.
            while (ask(FolderOp.PREPARE, "").rv == 0) Thread.sleep(5)
            assertEquals(-Errno.ENOENT, ask(FolderOp.PREPARE, "").rv)
        }
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 5_000))
        (programs + seen).forEach { it.join() }
        assertEquals(0, File(base, "tree").list()!!.size)
        assertEquals(-Errno.ENOTCONN, ask(FolderOp.PREPARE, "").rv)
    }

    @Test fun whatDidntGetThereGoesWithTheNextMount() {
        changeThere("old", "before")
        there("gone").mkdir()
        mount(waitMs = 500, pauseMs = 200)
        write("gone/x", "0")
        settle()
        write("old", "after")
        write("new", "fresh")
        write("gone/x", "1")
        server.down = true
        server.cut()
        assertEquals(FolderTree.Ejected.UNSENT, tree.eject(anyway = true, waitMs = 700))
        assertEquals("before", there("old").readText())
        there("gone/x").delete()
        there("gone").delete()
        assertEquals(3, FolderKept(base, disk).count(here("").path.trimEnd('/')))

        server.down = false
        mount()
        assertEquals("after", String(read("old")))
        settle()
        assertEquals("after", there("old").readText())
        assertEquals("fresh", there("new").readText())
        assertEquals("1", there("gone/x").readText())
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 2_000))
        assertEquals(listOf("tree"), names(base))
    }

    @Test fun whatWasChangedThereMeanwhileIsKeptToo() {
        changeThere("old", "before")
        mount(waitMs = 500)
        assertEquals("before", String(read("old")))
        ok(ask(FolderOp.OPEN, "old", "", 0, O_WRONLY.toLong()))
        server.down = true
        server.cut()
        here("old").writeText("mine")
        close("old")
        Thread.sleep(50)
        // TAWC is gone at once: nothing tidied up.
        tree.stop()
        changeThere("old", "theirs", 1_700_009_999)
        server.down = false
        mount()
        settle()
        assertEquals("theirs", there("old").readText())
        assertEquals("mine", there(names(there).single { it.startsWith("old.conflict-") }).readText())
    }

    @Test fun watchedFoldersFollowWhatHappensThere() {
        mount()
        ok(ask(FolderOp.WATCH, ""))
        changeThere("came", "1")
        val until = System.currentTimeMillis() + 5_000
        while (!here("came").exists() && System.currentTimeMillis() < until) {
            skipped += 1_000
            Thread.sleep(20)
        }
        assertTrue(here("came").exists())
    }

    @Test fun oldCopiesGoWhenThereIsTooMuch() {
        for (i in 1..8) changeThere("f$i", "$i".repeat(1000))
        mount(cache = 4000)
        for (i in 1..8) assertEquals(1000, read("f$i").size)
        skipped += 120_000
        tree.wakeTimer()
        val until = System.currentTimeMillis() + 5_000
        while (here("f1").readBytes()[0] != 0.toByte() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals("a placeholder again", 0, here("f1").readBytes()[0].toInt())
        assertEquals("1".repeat(1000), String(read("f1")))
    }

    @Test fun anIdleConnectionIsClosedAndComesBack() {
        changeThere("a", "1")
        mount()
        assertEquals(1, server.connections.get())
        skipped += 10 * 60_000
        val until = System.currentTimeMillis() + 5_000
        while (log.none { "idle" in it } && tree.lineIsUp && System.currentTimeMillis() < until) Thread.sleep(10)
        assertFalse(tree.lineIsUp)
        assertEquals("1", String(read("a")))
        assertEquals(2, server.connections.get())
    }

    @Test fun linkTexts() {
        assertEquals("../../a/b", Links.here("/srv/x", 2, "/srv/x/a/b"))
        assertEquals("a", Links.here("/srv/x", 0, "/srv/x/a"))
        assertEquals(".", Links.here("/srv/x", 0, "/srv/x"))
        assertEquals("/.outside-this-folder/srv/xy", Links.here("/srv/x", 0, "/srv/xy"))
        assertEquals("../b", Links.here("/srv/x", 1, "./../c/../b"))
        assertEquals("/.outside-this-folder/c/../../../b", Links.here("/srv/x", 1, "c/../../../b"))
        assertEquals("../etc/passwd", Links.here("/", 1, "/etc/passwd"))
    }

    @Test fun journalSurvivesAndFollowsRenames() {
        val f = File(base, "j")
        val j = FolderJournal(f)
        val e = FolderJournal.Entry(Version(1, 2), Local(3, 4, 5), null)
        val n = FolderJournal.Entry(null, Local(-1, 0, 0), 0x1A4)
        j.put("a/\u00e9 \n\"x", e)
        j.put("b", n)
        j.put("c", n)
        j.moving("a", "z/a") { assertEquals("a/\u00e9 \n\"x", FolderJournal.read(f)["z/a/\u00e9 \n\"x"]!!.was); 0 }
        j.remove("c")
        assertEquals(mapOf("z/a/\u00e9 \n\"x" to e, "b" to n), FolderJournal.read(f))
        f.appendText("[\"+\",\"half")
        assertEquals(2, FolderJournal.read(f).size)
        j.clear()
        assertFalse(f.exists())
    }

    // ---- nothing gets lost ----

    private fun open(path: String, vararg flags: Int) = ok(ask(FolderOp.OPEN, path, "", 0, flags.sum().toLong(), 0x1B6))

    /** Gone at once, as when Android ends TAWC. */
    private fun crash() {
        server.down = true
        server.cut()
        tree.stop()
        server.down = false
    }

    private fun conflictOf(name: String) = there(names(there).single { it.startsWith("$name.conflict-") })

    @Test fun aListingBetweenTheAnswerAndTheOpenLosesNothing() {
        changeThere("doc", "before")
        mount()
        skipped += 10_000
        open("doc", O_WRONLY, O_TRUNC)
        val asked = server.requests.get()
        ok(ask(FolderOp.PREPARE, "x"))
        Thread.sleep(150)
        assertTrue("there was a listing", server.requests.get() > asked || log.isEmpty())
        here("doc").writeText("after")
        disk.openForWriting += here("doc").path
        close("doc")
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 3_000))
        assertEquals("after", there("doc").readText())
    }

    @Test fun aFullDiskThereLeavesTheOldFileWhole() {
        changeThere("doc", "before")
        mount()
        server.refuse = { type, _ -> if (type == 6) 4 else null }
        write("doc", "after")
        write("new", "fresh")
        soon { tree.unsent().failed == 2 }
        assertEquals("before", there("doc").readText())
        assertEquals(listOf("doc", "new"), names(there))
        server.refuse = { _, _ -> null }
        tree.retry()
        settle()
        assertEquals("after", there("doc").readText())
        assertEquals("fresh", there("new").readText())
        assertEquals(listOf("doc", "new"), names(there))
    }

    @Test fun deletedAndMadeAgainWhileTheLineIsLost() {
        for (i in 0..20) changeThere("f$i", "old $i")
        mount()
        ok(ask(FolderOp.UNLINK, "f0"))
        settle()
        server.silent = true
        for (i in 1..20) ok(ask(FolderOp.UNLINK, "f$i"))
        server.cut()
        server.silent = false
        for (i in 1..20) write("f$i", "new $i")
        settle()
        assertEquals((1..20).map { "f$it" }.sorted(), names(there))
        for (i in 1..20) assertEquals("new $i", there("f$i").readText())
        look()
        assertEquals(20, names(here("")).size)
    }

    @Test fun aFileThatChangesWhileItIsFetched() {
        for (flags in listOf(0, O_WRONLY)) {
            val name = "f$flags"
            changeThere(name, "1".repeat(900_000))
            if (flags == 0) mount() else look()
            server.before = { type, path ->
                if (type == 5 && path.endsWith(name)) {
                    server.before = { _, _ -> }
                    changeThere(name, "2".repeat(900_000), 1_700_000_777)
                    // And a listing sees it before the contents are all here.
                    skipped += 60_000
                    thread { ask(FolderOp.PREPARE, "x") }
                    Thread.sleep(100)
                }
            }
            open(name, flags)
            assertEquals("2".repeat(900_000), here(name).readText())
        }
    }

    @Test fun whatIsFetchedAheadDoesntOverwriteWhatAProgramWrites() {
        for (i in 10..40) changeThere("f$i", "old $i")
        mount()
        server.delayMs = 15
        for (i in 10..14) read("f$i")
        for (i in 15..34) write("f$i", "new, and longer $i")
        settle()
        for (i in 15..34) assertEquals("new, and longer $i", there("f$i").readText())
    }

    @Test fun aFileThatWasNeverReadKeepsBothToo() {
        changeThere("doc", "first")
        changeThere("other", "first")
        mount()
        open("doc", O_WRONLY, O_TRUNC)
        server.down = true
        server.cut()
        here("doc").writeText("mine")
        close("doc")
        changeThere("doc", "theirs", 1_700_009_000)
        server.down = false
        settle()
        assertEquals("theirs", there("doc").readText())
        assertEquals("mine", conflictOf("doc").readText())
        // Nor is it known for one that another file was put over.
        write("tmp", "mine too".toByteArray(), close = false)
        changeThere("other", "theirs", 1_700_009_000)
        ok(ask(FolderOp.RENAME, "tmp", "other"))
        disk.openForWriting -= here("tmp").path
        close("other")
        settle()
        assertEquals("theirs", there("other").readText())
        assertEquals("mine too", conflictOf("other").readText())
    }

    @Test fun anOldNameThatAnotherFileGotStays() {
        changeThere("doc", "old")
        changeThere("good", "good")
        mount(pauseMs = 300)
        write("doc", "new")
        ok(ask(FolderOp.RENAME, "doc", "doc.bak"))
        ok(ask(FolderOp.RENAME, "good", "doc"))
        settle()
        assertEquals("good", there("doc").readText())
        assertEquals("new", there("doc.bak").readText())
        assertEquals(listOf("doc", "doc.bak"), names(there))
    }

    @Test fun aFileReplacedByOneThatIsThereAlreadyLeavesNothingBehind() {
        changeThere("good", "good")
        mount(pauseMs = 300)
        write("tmp", "new")
        ok(ask(FolderOp.RENAME, "tmp", "doc"))
        ok(ask(FolderOp.RENAME, "good", "doc"))
        settle()
        soon { names(there) == listOf("doc") }
        assertEquals("good", there("doc").readText())
        look()
        assertEquals(listOf("doc"), names(here("")))
    }

    @Test fun changedThereDuringTheUpload() {
        val b = Random(5).nextBytes(3 shl 20)
        changeThere("big", "old")
        mount()
        server.before = { type, _ ->
            if (type == 6) {
                server.before = { _, _ -> }
                changeThere("big", "theirs", 1_700_009_000)
            }
        }
        write("big", b)
        settle()
        assertEquals("theirs", there("big").readText())
        assertArrayEquals(b, conflictOf("big").readBytes())
    }

    @Test fun aFolderThereInTheWayOfWhatWaits() {
        there("p").mkdir()
        mount(waitMs = 500, pauseMs = 200)
        write("x", "mine")
        write("p/q", "deep")
        crash()
        there("x").delete()
        there("x").mkdir()
        there("p").deleteRecursively()
        changeThere("p", "a file now")
        mount()
        settle()
        assertEquals("mine", conflictOf("x").readText())
        assertEquals("deep", File(conflictOf("p"), "q").readText())
        assertEquals("a file now", there("p").readText())
    }

    @Test fun whatCantBePutBackStaysAside() {
        there("p").mkdir()
        mount(waitMs = 500, pauseMs = 200)
        write("p/q", "deep")
        crash()
        there("p").deleteRecursively()
        server.refuse = { type, path -> if (type == 14 && path.endsWith("/p")) 3 else null }
        mount()
        assertEquals(1, tree.unsent().failed)
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 1_000))
        assertEquals(1, FolderKept(base, disk).count("$base/tree"))
        server.refuse = { _, _ -> null }
        mount()
        settle()
        assertEquals("deep", there("p/q").readText())
    }

    @Test fun anEditThatKeepsSizeAndDateGoesThere() {
        changeThere("song", "aaaa")
        mount()
        open("song", O_WRONLY)
        here("song").writeText("bbbb")
        ok(ask(FolderOp.UTIMES, "song", "", 0, 0, FolderDisk.OMIT_NS, 1_700_000_500, 0))
        close("song")
        settle()
        assertEquals("bbbb", there("song").readText())
        assertEquals(1_700_000_500_000, there("song").lastModified())
    }

    @Test fun serversWhoseRenameDoesntReplace() {
        server.replaces = false
        changeThere("doc", "1")
        changeThere("a", "a")
        changeThere("b", "b")
        mount()
        write("new", "fresh")
        write("doc", "2")
        ok(ask(FolderOp.RENAME, "a", "b"))
        settle()
        write(".tmp", "3")
        ok(ask(FolderOp.RENAME, ".tmp", "doc"))
        settle()
        assertEquals(listOf("b", "doc", "new"), names(there))
        assertEquals(listOf("a", "3", "fresh"), names(there).map { there(it).readText() })
    }

    @Test fun filesThatWaitGoToAnotherPlaceOnlyIfWanted() {
        mount(waitMs = 500, pauseMs = 200, target = "one")
        write("doc", "mine")
        crash()
        val before = there
        there = tmp.newFolder("elsewhere")
        mount(start = false, target = "two") { n, old -> assertEquals(1 to "one", n to old); false }
        assertEquals(Errno.ECANCELED, (runCatching { tree.start() }.exceptionOrNull() as Failure).errno)
        assertEquals(emptyList<String>(), names(there))
        assertEquals(1, FolderKept(base, disk).count("$base/tree"))
        // The same place again: nothing to ask.
        val other = there
        there = before
        mount(target = "one") { _, _ -> throw AssertionError("asked") }
        settle()
        assertEquals("mine", there("doc").readText())
        assertEquals(emptyList<String>(), names(other))
    }

    @Test fun halfAnUploadInPlaceIsMadeWholeByTheNextMount() {
        val b = Random(6).nextBytes(5 shl 20)
        changeThere("doc", "old".repeat(1000))
        // The folder takes no new names.
        server.refuse = { type, path -> if (type == 3 && FolderTree.UPLOAD in path) 3 else null }
        mount(waitMs = 500)
        server.before = { type, _ -> if (type == 6 && server.taken.get() > 1 shl 20) Thread.sleep(100) }
        write("doc", b)
        soon { server.taken.get() > 1 shl 20 }
        crash()
        server.before = { _, _ -> }
        assertTrue("${there("doc").length()}", there("doc").length() in 1 until b.size)
        mount()
        settle()
        assertArrayEquals(b, there("doc").readBytes())
        assertEquals(listOf("doc"), names(there))
    }

    @Test fun foldersThatCantBeWatched() {
        disk.blind = true
        mount()
        open("doc", O_WRONLY, O_CREAT)
        here("doc").writeText("text")
        soon { there("doc").exists() && there("doc").readText() == "text" }
        open("doc", O_WRONLY)
        here("doc").writeText("more")
        assertEquals(FolderTree.Ejected.DONE, tree.eject(anyway = false, waitMs = 5_000))
        assertEquals("more", there("doc").readText())
    }

    @Test fun aFolderThatCantBeListedSaysSo() {
        there("x").mkdir()
        changeThere("x/known", "1")
        server.refuse = { type, path -> if (type == 11 && path.endsWith("/x")) 3 else null }
        mount()
        assertEquals(-Errno.EACCES, ask(FolderOp.OPEN, "x", "", 0, 0).rv)
        assertEquals("1", String(read("x/known")))
        server.refuse = { _, _ -> null }
        skipped += 60_000
        ok(ask(FolderOp.OPEN, "x", "", 0, 0))
        assertEquals(listOf("known"), names(here("x")))
    }

    @Test fun writtenWithoutAQuestion() {
        changeThere("doc", "before")
        changeThere("hollow", "before")
        mount()
        read("doc")
        write("other", "1")
        settle()
        skipped += 10_000
        for (name in listOf("doc", "hollow")) {
            here(name).writeText("after it was stopped")
            close(name)
        }
        soon { there("doc").readText() == "after it was stopped" }
        // Nobody knows what that one was made on.
        soon { names(there).any { it.startsWith("hollow.conflict-") } }
        settle()
        assertEquals("before", there("hollow").readText())
        assertEquals("after it was stopped", conflictOf("hollow").readText())
    }

    @Test fun theMarkOfAHollowFileIsNotCopied() {
        changeThere("a", "1")
        mount()
        val seen = disk.lstat(here("a").path)!!
        assertTrue(seen.hollow)
        ok(ask(FolderOp.UTIMES, "a", "", 0, 5, 6, 1_700_000_600, 0))
        assertTrue("stays", disk.lstat(here("a").path)!!.hollow)
        assertEquals("1", String(read("a")))
        assertFalse(disk.lstat(here("a").path)!!.hollow)
        // As `cp -p` does it, with what it saw before it opened the file.
        write("b", "1".toByteArray(), close = false)
        ok(ask(FolderOp.UTIMES, "b", "", 0, 5, FolderDisk.HOLLOW_NS, 1_700_000_500, 0))
        close("b")
        settle()
        assertEquals("1", there("b").readText())
    }

    @Test fun twoFoldersOfTheSamePlace() {
        val b = Random(7).nextBytes(6 shl 20)
        mount()
        val first = tree
        val second = tmp.newFolder("second").also { File(it, "tree").mkdir() }
        fun line(name: String) = FolderLine(name, ::now, { log += it }) { server.connect() }
        val other = FolderTree(second, there.path, false, disk, line("main2"), line("bulk2"), streams, FolderTree.Settings(NOFOLLOW, ::now, waitMs = 3_000))
        other.start()
        server.delayMs = 2
        write("big", b)
        while (first.isBusy || first.unsent().files > 0) {
            skipped += 30_000
            other.handle(FolderOp.PREPARE, 0, LongArray(4), "x", "")
            Thread.sleep(5)
        }
        other.stop()
        assertArrayEquals(b, there("big").readBytes())
        assertEquals("$log", 0, log.count { "failed" in it })
    }

    @Test fun linksThatGoUpAfterALink() {
        there("deep/v/one").mkdirs()
        changeThere("deep/x", "wrong")
        changeThere("deep/v/x", "right")
        Files.createSymbolicLink(there("deep/current").toPath(), File("v/one").toPath())
        Files.createSymbolicLink(there("deep/l").toPath(), File("current/../x").toPath())
        mount()
        assertEquals("right", String(read("deep/l")))
        assertEquals("right", here("deep/l").readText())
        assertEquals("current/../x", String(ok(ask(FolderOp.READLINK, "deep/l")).data!!))
    }

    @Test fun endedWhileItPutsAWaitingFileBack() {
        File(base, "kept").mkdir()
        File(base, "kept/1").writeText("mine")
        File(base, "kept.json").writeText("""[{"path":"doc","file":"1","base":[3,4]}]""")
        disk.place("$base/s", here("doc").path, 1000, 0x1A4, 5, 6)
        FolderJournal(File(base, FolderKept.JOURNAL)).put("doc", FolderJournal.Entry(Version(3, 4), Local(-1, 0, 0), null, from = "1"))
        val kept = FolderKept(base, disk)
        assertEquals(1, kept.count("$base/tree"))
        val i = kept.collect("$base/tree").single()
        assertEquals("doc" to Version(3, 4), i.path to i.entry.base)
        assertEquals("mine", File(kept.pathOf(i)).readText())
    }

    @Test fun endedWhileItRenames() {
        here("old").writeText("mine")
        val j = FolderJournal(File(base, FolderKept.JOURNAL))
        j.put("old", FolderJournal.Entry(null, Local(-1, 0, 0), null))
        runCatching { j.moving("old", "new") { error("TAWC ended") } }
        val kept = FolderKept(base, disk)
        val i = kept.collect("$base/tree").single()
        assertEquals("new", i.path)
        assertEquals("mine", File(kept.pathOf(i)).readText())
    }

    @Test fun twoChangesInOneTick() {
        mount()
        write("doc", "1")
        var n = 0
        server.before = { type, path ->
            // While it is being read: the same size again, and as soon as it goes.
            if (type == 3 && FolderTree.UPLOAD in path && n++ == 0) here("doc").writeText("2")
        }
        settle()
        tree.closed(disk.watches[here("").path.trimEnd('/')]!!, "doc")
        settle()
        assertEquals("2", there("doc").readText())
    }

    @Test fun whatIsBeingWrittenIsNotUploaded() {
        changeThere("log", "0")
        mount()
        // `>> log` again and again, and then one that takes a while.
        write("log", "1")
        open("log", O_WRONLY)
        disk.openForWriting += here("log").path
        for (i in 2..30) {
            here("log").appendText("$i")
            // Slow enough for an upload to come in between.
            Thread.sleep(if (i % 5 == 0) 90 else 2)
        }
        assertEquals("0", there("log").readText())
        // Renamed all the same, and something asks for it to go.
        ok(ask(FolderOp.RENAME, "log", "log2"))
        disk.openForWriting += here("log2").path
        tree.retry()
        here("log2").appendText("end")
        Thread.sleep(100)
        disk.openForWriting.clear()
        close("log2")
        settle()
        assertEquals((1..30).joinToString("") + "end", there("log2").readText())
        assertEquals(listOf("log2"), names(there))
        look()
        assertEquals((1..30).joinToString("") + "end", String(read("log2")))
    }

    @Test fun afterAConflictTheNameHasTheirs() {
        changeThere("doc", "v1")
        mount(pauseMs = 300, waitMs = 500)
        write("doc", "mine, and longer")
        // Closed and known to be: the upload began.
        server.silent = true
        Thread.sleep(500)
        crash()
        server.silent = false
        changeThere("doc", "v2", 1_700_009_000)
        mount()
        settle()
        assertEquals("v2", there("doc").readText())
        assertEquals("mine, and longer", conflictOf("doc").readText())
        assertEquals("v2", String(read("doc")))
        look()
        assertEquals("v2", String(read("doc")))
        assertEquals(2, names(here("")).size)
        // Whoever goes on from there replaces it, once.
        write("doc", "v3")
        settle()
        assertEquals("v3", there("doc").readText())
        assertEquals(2, names(there).size)
    }

    @Test fun deletesThatAreRepeatedDontHitWhatWasMovedThere() {
        for (i in 0..9) {
            changeThere("a$i", "new $i")
            changeThere("b$i", "old $i")
        }
        mount()
        ok(ask(FolderOp.UNLINK, "b0"))
        settle()
        server.mute = true
        val moves = (1..9).map { i ->
            ok(ask(FolderOp.UNLINK, "b$i"))
            thread { ask(FolderOp.RENAME, "a$i", "b$i") }
        }
        Thread.sleep(300)
        server.cut()
        server.mute = false
        moves.forEach { it.join() }
        settle()
        for (i in 1..9) assertEquals("new $i", there("b$i").readText())
        look()
        assertEquals("new 5", String(read("b5")))
    }

    @Test fun halfASaveReplacesNothing() {
        changeThere("doc", "all of it")
        mount()
        open("doc", O_WRONLY, O_TRUNC)
        here("doc").writeText("all o")
        disk.openForWriting += here("doc").path
        Thread.sleep(100)
        crash()
        disk.openForWriting.clear()
        mount()
        settle()
        assertEquals("all of it", there("doc").readText())
        assertEquals("all o", conflictOf("doc").readText())
        assertEquals("all of it", String(read("doc")))
    }

    @Test fun afterAPowerCutNothingIsSure() {
        fun kept(line: String): Version? {
            File(base, FolderKept.JOURNAL).writeText("[\"b\",\"another\"]\n$line\n")
            here("doc").writeText("zeros?")
            return FolderKept(base, disk).collect("$base/tree").last().entry.base
        }
        assertEquals(Version.UNKNOWN, kept("""["+","doc",[3,4],null,null,null,1]"""))
        assertEquals(Version(3, 4), kept("""["+","doc",[3,4],null,null,null,2]"""))
        assertEquals(null, kept("""["+","doc",null,null,null,null,0]"""))
    }

    @Test fun anUploadDoesntHoldUpPrograms() {
        changeThere("doc", "0")
        mount(waitMs = 10_000, pauseMs = 200)
        write("doc", "1")
        server.down = true
        server.cut()
        Thread.sleep(500)
        fun quick(what: String, f: () -> Unit) {
            val t = System.nanoTime()
            f()
            val ms = (System.nanoTime() - t) / 1_000_000
            assertTrue("$what: $ms ms", ms < 400)
        }
        quick("open") { open("doc", O_WRONLY) }
        here("doc").writeText("33")
        close("doc")
        quick("rename") { ok(ask(FolderOp.RENAME, "doc", "doc2")) }
        quick("chmod") { ok(ask(FolderOp.CHMOD, "doc2", "", 0, 0x180)) }
        server.down = false
        settle()
        assertEquals(listOf("doc2"), names(there))
        assertEquals("33", there("doc2").readText())
    }

    @Test fun aLargeUploadMakesWay() {
        val b = Random(8).nextBytes(6 shl 20)
        mount()
        server.before = { type, _ -> if (type == 6) Thread.sleep(40) }
        write("big", b)
        soon { server.taken.get() > 1 shl 20 }
        val t = System.nanoTime()
        open("big", O_WRONLY)
        assertTrue("waited ${(System.nanoTime() - t) / 1_000_000} ms", System.nanoTime() - t < 1_500_000_000)
        server.before = { _, _ -> }
        b[5] = 0
        here("big").writeBytes(b)
        close("big")
        settle()
        assertArrayEquals(b, there("big").readBytes())
        soon { names(there) == listOf("big") }
    }

    @Test fun whatItWasCalledThereGoesAfterARestartToo() {
        changeThere("index", "old")
        mount(pauseMs = 400)
        write("index.lock", "new")
        ok(ask(FolderOp.RENAME, "index.lock", "index"))
        soon { "index.lock" in names(there) }
        crash()
        mount()
        settle()
        soon { names(there) == listOf("index") }
        assertEquals("new", there("index").readText())
        look()
        assertEquals(listOf("index"), names(here("")))
    }

    @Test fun endedBeforeItRenamed() {
        here("doc").writeText("old")
        here(".tmp").writeText("new")
        val j = FolderJournal(File(base, FolderKept.JOURNAL))
        j.put(".tmp", FolderJournal.Entry(null, Local(-1, 0, 0), null))
        runCatching { j.moving(".tmp", "doc") { error("TAWC ended") } }
        val kept = FolderKept(base, disk)
        val i = kept.collect("$base/tree").single()
        assertEquals("doc" to "new", i.path to File(kept.pathOf(i)).readText())
    }

    @Test fun aRenameThatFailsHereChangesNothing() {
        val f = File(base, "j")
        val j = FolderJournal(f)
        j.put("a", FolderJournal.Entry(Version(1, 2), null, null))
        j.put("b", FolderJournal.Entry(Version(3, 4), null, null))
        assertEquals(-5, j.moving("a", "b") { -5 })
        assertEquals(listOf(Version(1, 2), Version(3, 4)), FolderJournal.read(f).let { listOf(it["a"]!!.base, it["b"]!!.base) })
    }

    @Test fun aShorterFileHasNoTail() {
        changeThere("doc", "a long text")
        mount()
        assertEquals("a long text", String(read("doc")))
        changeThere("doc", "short", 1_700_009_000)
        disk.full = true
        look()
        disk.full = false
        assertEquals("short", String(read("doc")))
    }

    @Test fun anUploadInPlaceGoesOnAfterACut() {
        val b = Random(9).nextBytes(5 shl 20)
        changeThere("doc", "old")
        server.refuse = { type, path -> if (type == 3 && FolderTree.UPLOAD in path) 3 else null }
        mount()
        server.before = { type, _ -> if (type == 6 && server.taken.get() > 1 shl 20) Thread.sleep(50) }
        write("doc", b)
        soon { server.taken.get() > 1 shl 20 }
        server.cut()
        server.before = { _, _ -> }
        settle()
        assertArrayEquals(b, there("doc").readBytes())
        assertEquals(0, tree.unsent().failed)
    }

    @Test fun aRenameOverAFileThatChangedThereKeepsBoth() {
        changeThere("doc", "v1")
        mount()
        write(".tmp", "mine")
        settle()
        skipped += 10_000
        changeThere("doc", "v2", 1_700_009_000)
        ok(ask(FolderOp.RENAME, ".tmp", "doc"))
        settle()
        assertEquals("v2", there("doc").readText())
        assertEquals("mine", conflictOf("doc").readText())
        soon { names(there).size == 2 }
        assertEquals("v2", String(read("doc")))
    }

    /** The listing that the rename itself starts is quicker than the rename. */
    @Test fun aRenameOverAFileDoesntTakeWhatItJustListedForKnown() {
        for (uploaded in listOf(true, false)) {
            changeThere("doc$uploaded", "v1")
            if (uploaded) mount() else { skipped += 60_000; ok(ask(FolderOp.OPEN, "", "", 0, 0)) }
            write(".tmp", "mine")
            if (uploaded) settle()
            changeThere("doc$uploaded", "v2", 1_700_009_000)
            // So old that it is listed before the rename goes on.
            skipped += 60_000
            ok(ask(FolderOp.RENAME, ".tmp", "doc$uploaded"))
            settle()
            assertEquals("v2", there("doc$uploaded").readText())
            assertEquals("mine", conflictOf("doc$uploaded").readText())
        }
    }

    @Test fun aRenameOverAFileThatChangedThereJustNowKeepsBoth() {
        changeThere("doc", "v1")
        mount()
        write(".tmp", "mine")
        settle()
        changeThere("doc", "v2", 1_700_009_000)
        ok(ask(FolderOp.RENAME, ".tmp", "doc"))
        settle()
        assertEquals("v2", there("doc").readText())
        assertEquals("mine", conflictOf("doc").readText())
        soon { names(there).size == 2 }
        assertEquals("v2", String(read("doc")))
    }

    @Test fun datesOfAFileThatIsStillOpen() {
        changeThere("doc", "1")
        mount()
        open("doc", O_WRONLY)
        disk.openForWriting += here("doc").path
        ok(ask(FolderOp.UTIMES, "doc", "", 0, 0, FolderDisk.OMIT_NS, 1_700_000_500, 0))
        here("doc").writeText("2")
        ok(ask(FolderOp.UTIMES, "doc", "", 0, 0, FolderDisk.OMIT_NS, 1_700_000_500, 0))
        close("doc")
        settle()
        assertEquals("2", there("doc").readText())
        assertEquals(1_700_000_500_000, there("doc").lastModified())
    }

    @Test fun uploadsIntoAFolderThatIsGoneThere() {
        there("d").mkdir()
        mount(pauseMs = 300)
        write("d/doc", "text")
        there("d/doc").delete()
        there("d").delete()
        settle()
        assertEquals("text", there("d/doc").readText())
    }

    @Test fun withoutANetworkItTriesLessAndLess() {
        mount(pauseMs = 200)
        write("doc", "2")
        server.down = true
        server.cut()
        soon { server.failed.get() > 0 }
        skipped += 600
        soon { server.failed.get() > 1 }
        val n = server.failed.get()
        Thread.sleep(900)
        assertEquals(n, server.failed.get())
        // Back: at once.
        server.down = false
        tree.networkChanged()
        val t = System.nanoTime()
        settle()
        assertTrue(System.nanoTime() - t < 900_000_000)
        assertEquals("2", there("doc").readText())
    }

    @Test fun aWalkThroughManyFolders() {
        var folders = 0
        fun make(d: File, deep: Int) {
            folders++
            if (deep > 0) for (i in 1..3) make(File(d, "d$i").also { it.mkdir() }, deep - 1) else File(d, "file").writeText("x")
        }
        make(there, 4)
        mount()
        server.delayMs = 10
        fun walk(path: String): Int {
            ok(ask(FolderOp.OPEN, path, "", 0, 0))
            return 1 + here(path).listFiles()!!.filter { it.isDirectory }.sumOf { walk(if (path.isEmpty()) it.name else "$path/${it.name}") }
        }
        for (i in 1..2) {
            val t = System.nanoTime()
            assertEquals(folders, walk(""))
            val ms = (System.nanoTime() - t) / 1_000_000
            assertTrue("$ms ms", ms < folders * 15)
            skipped += 60_000
        }
    }

    /** In ways there and back: one listing takes two, a small file two. */
    @Test fun roundTrips() {
        for (i in 1..3) { there("d$i").mkdir(); changeThere("d$i/f", "x".repeat(200)) }
        mount()
        fun ways(f: () -> Unit): Long {
            val t = System.nanoTime()
            f()
            return (System.nanoTime() - t) / 1_000_000 / server.delayMs
        }
        server.delayMs = 100
        assertEquals(2, ways { ok(ask(FolderOp.PREPARE, "d1/f")) })
        assertEquals(2, ways { ok(ask(FolderOp.OPEN, "d1/f", "", 0, 0)) })
    }

    private companion object {
        const val NOFOLLOW = 0x20000
        const val O_WRONLY = 1
        const val O_CREAT = 0x40
        const val O_TRUNC = 0x200
    }
}
