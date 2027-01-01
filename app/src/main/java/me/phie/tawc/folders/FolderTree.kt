package me.phie.tawc.folders

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** What tawcroot asks (`TAWC_ROP_*` in tawcroot/include/remote.h). */
internal object FolderOp {
    const val PREPARE = 1
    const val OPEN = 2
    const val UNLINK = 3
    const val MKDIR = 4
    const val RENAME = 5
    const val SYMLINK = 6
    const val CHMOD = 7
    const val UTIMES = 8
    const val TRUNCATE = 9
    const val STATFS = 10
    const val FDPATH = 11
    const val CREATE = 12
    const val READLINK = 13
    const val WATCH = 14
}

/**
 * A folder on another machine, kept in step with the folder `tree` that the
 * distro has bound (notes/remote-folders.md). `tree` has an empty file of the
 * right size for everything that is there; contents come when a program
 * opens one, and go back once it has closed it. tawcroot asks [handle]
 * before a program gets to see a path in it.
 *
 * Paths are bytes as Latin-1 text, without a slash in front; empty is the
 * folder itself.
 */
internal class FolderTree(
    private val base: File,
    /** On the other machine; empty: where a login starts. */
    private val remote: String,
    private val readOnly: Boolean,
    private val disk: FolderDisk,
    private val line: FolderLine,
    /** For large transfers, so that small ones don't queue behind them. */
    private val bulk: FolderLine,
    private val streams: FolderStreams,
    private val settings: Settings,
) {
    class Settings(
        /** Kernel flag O_NOFOLLOW, which differs between architectures. */
        val noFollow: Int,
        val now: () -> Long,
        val wall: () -> Long = System::currentTimeMillis,
        val log: (String) -> Unit = {},
        /** The other machine didn't take a file, and won't by itself. */
        val failed: (name: String, errno: Int) -> Unit = { _, _ -> },
        /** Both sides changed a file: the one from here is called [now] on the other machine. */
        val conflict: (name: String, now: String) -> Unit = { _, _ -> },
        /** Somebody can see the distro's windows: folders they watch are kept up to date. */
        val visible: () -> Boolean = { true },
        /** Files up to this size are fetched whole, larger ones as they are read. */
        val whole: Long = 1L shl 20,
        /** How much of local copies to keep. */
        val cache: Long = 512L shl 20,
        /** How long programs wait for the other machine. */
        val waitMs: Long = 20_000,
        /** Programs rename or delete a file right after writing it: an upload waits for that. */
        val pauseMs: Long = 400,
        val tickMs: Long = 5_000,
        /** Tells this device's unfinished uploads from others'. */
        val device: String = "0",
        /** The machine and the folder, in words. */
        val target: String = "",
        /** Whether [files] that wait and were meant for [before] may go to [target]. May ask the user. */
        val elsewhere: (files: Int, before: String) -> Boolean = { _, _ -> true },
    )

    /** [data] is at most 4096 bytes; [pass] goes along with it. */
    class Answer(val rv: Int, val data: ByteArray? = null, val pass: FolderStreams.Passed? = null)

    private class Node(@Volatile var name: String, @Volatile var parent: Node?, @Volatile var attr: Attr) {
        val kids = ConcurrentHashMap<String, Node>()
        @Volatile var listedAt = NEVER
        /** It may be entered but not listed. */
        @Volatile var unlistable = false
        /** When that was found out. */
        @Volatile var refusedAt = NEVER
        /** Where a link leads, as it is there. */
        @Volatile var link: String? = null
        /** The same without links on the way, where that matters. */
        @Volatile var leads: String? = null
        @Volatile var gone = false
        /** The version whose contents the local copy has. */
        @Volatile var have: Version? = null
        /** What was there when the changes here began; null: nothing. */
        @Volatile var base: Version? = null
        /** What an upload was last putting there: it may have arrived without anybody hearing of it. */
        @Volatile var ours: Version? = null
        /** The local copy when both were last the same. */
        @Volatile var synced: Local? = null
        /** Opened for writing at some point; until nothing is left to do. */
        @Volatile var touched = false
        /** A program was told that it may open it for writing, and does so any moment. For a new one the local file may still be missing. */
        @Volatile var heldUntil = 0L
        /** That program empties it, so its contents may not be here. */
        @Volatile var emptied = false
        /** A fetch began to fill it and didn't end. */
        @Volatile var partial = false
        /** Mode that the next upload sets. */
        @Volatile var modeTo: Int? = null
        /** Why the last upload failed, 0: it didn't. */
        @Volatile var failed = 0
        @Volatile var saved = Saved.OPEN
        /** Programs that wait for it, and how often an upload has stopped for that. */
        val wanted = AtomicInteger()
        @Volatile var yields = 0
        @Volatile var checkedAt = NEVER
        @Volatile var usedAt = 0L

        // Of a folder.
        var watch = -1
        /** Folders in and above it that programs listed one after the other, and when the last one was. */
        @Volatile var walks = 0
        @Volatile var walkedAt = NEVER
        /** The same for small files read in it. */
        var reads = 0
        var readAt = 0L
        /** A fetch or listing ahead of time runs. */
        @Volatile var ahead = false
        @Volatile var refreshing = false
        /** When the other machine last allowed a change in it. */
        @Volatile var allowedAt = NEVER
        /** It refused one that was only sent. */
        @Volatile var refuses = false
        /** Names being changed right now, by how many. */
        val busy = ConcurrentHashMap<String, Int>()
        /** When names were last changed from here. */
        val recent = ConcurrentHashMap<String, Long>()

        val path: String
            get() {
                val above = parent?.path ?: return ""
                return if (above.isEmpty()) name else "$above/$name"
            }
        val depth: Int get() = generateSequence(parent) { it.parent }.count()
    }

    private val now = settings.now
    private val tree = "$base/tree"
    private val staging = "$base/tmp"
    private val numbers = AtomicInteger()
    private val root = Node("", null, Attr(0, Attr.DIR or 0x1ED, 0, 0))
    /** [remote] as the other machine resolves it. */
    private lateinit var remoteRoot: String
    /** Nodes and the local copies change together. */
    private val lock = Any()
    private val journal = FolderJournal(File(base, FolderKept.JOURNAL))
    private val kept = FolderKept(base, disk)
    private val ready = CompletableFuture<Unit>()
    @Volatile private var stopping = false
    /** Ejected just now: the folder itself isn't there for a moment. */
    @Volatile private var away = false

    private val watches = ConcurrentHashMap<Int, Node>()
    private val pending = ConcurrentHashMap.newKeySet<Node>()
    /** Names over there of files that were renamed here before their upload, and the file each belonged to. */
    private val leftovers = ConcurrentHashMap<String, Left>()
    /** Files over there that may be left from uploads that broke off. */
    private val halves = ConcurrentHashMap.newKeySet<String>()
    /** Folders move only while nothing in them is being uploaded. */
    private val moves = ReentrantReadWriteLock()
    /** How many want to do that. */
    private val movers = AtomicInteger()
    /** Changes that were sent and not answered yet. */
    private val unanswered = AtomicInteger()
    private val open = ConcurrentHashMap<String, Node>()
    /** Folders programs have a watch on. */
    private val followed = ConcurrentHashMap<Node, Follow>()
    /** Files whose contents are here, by size. */
    private val copies = ConcurrentHashMap<Node, Long>()

    /** Files opened for writing that something is left to do for ([Node.touched]). */
    private val inHand = ConcurrentHashMap.newKeySet<Node>()
    /** Files whose upload runs. */
    private val sending = ConcurrentHashMap.newKeySet<Node>()
    /** Files of an earlier mount that couldn't be put back, and why. */
    private var stuck = emptyList<FolderKept.Item>()
    private var stuckBy = 0
    /** Programs that change something right now, and whether the next ones have to wait. */
    private val changing = AtomicInteger()
    @Volatile private var closing = false

    /** An upload makes way for a program, and begins again later. */
    private class Yield : RuntimeException("for a program")

    /** Uploads make way for [f], which needs [n] to itself. */
    private inline fun <T> own(n: Node, f: () -> T): T {
        n.wanted.incrementAndGet()
        try {
            return synchronized(n) { f() }
        } finally {
            n.wanted.decrementAndGet()
        }
    }

    /** What a file that was renamed here before its upload had been there. */
    private class Left(val node: Node, val base: Version?, val ours: Version?)

    private class Follow(@Volatile var every: Long, @Volatile var next: Long)

    private val uploads = pool("upload", 8)
    private val ahead = pool("ahead", 32)
    private val answers = pool("answer", 4)
    private val timer = ScheduledThreadPoolExecutor(1) { daemon("timer", it) }.apply {
        setKeepAliveTime(5, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    private fun daemon(what: String, r: Runnable) = Thread(r, "folder-$what").apply { isDaemon = true }

    /** [stop] interrupts what runs in it. Nothing that goes wrong there may end TAWC. */
    private fun pool(what: String, n: Int) = object : ThreadPoolExecutor(n, n, 5, TimeUnit.SECONDS, LinkedBlockingQueue(), { daemon(what, it) }) {
        override fun execute(command: Runnable) = super.execute {
            try {
                command.run()
            } catch (t: Throwable) {
                if (!stopping) log("$what: $t")
            }
        }
    }.apply { allowCoreThreadTimeOut(true) }

    // ---- the connection ----

    private fun <T> net(waitMs: Long = settings.waitMs, f: (Sftp, again: Boolean) -> T): T = line.use(waitMs) { s, again ->
        repeatLost(s)
        f(s, again)
    }

    /** [net] for a transfer of [size] bytes. */
    private fun <T> transfer(size: Long, waitMs: Long = settings.waitMs, f: (Sftp, again: Boolean) -> T): T {
        if (size > LARGE) {
            if (bulk.isUp) return bulk.use(waitMs, f)
            bulk.warmUp()
        }
        return net(waitMs, f)
    }

    private fun far(path: String) = when {
        path.isEmpty() -> remoteRoot
        remoteRoot == "/" -> "/$path"
        else -> "$remoteRoot/$path"
    }
    private fun far(n: Node) = far(n.path)
    private fun near(path: String) = if (path.isEmpty()) tree else "$tree/$path"
    private fun near(n: Node) = near(n.path)
    private fun below(d: Node, name: String) = d.path.let { if (it.isEmpty()) name else "$it/$name" }
    private fun stage() = "$staging/${numbers.incrementAndGet()}"

    // ---- start and end ----

    /**
     * Connects and lists the folder. Programs that ask meanwhile wait.
     * Blocking. Throws what the connection said, or [Failure]: ENOTDIR if it
     * is no folder.
     */
    fun start() {
        try {
            line.connectNow()
            val waiting = kept.collect(tree)
            val goal = File(base, "target")
            val before = runCatching { goal.readText() }.getOrNull()
            if (waiting.isNotEmpty() && before != null && before != settings.target && !settings.elsewhere(waiting.size, before)) fail(Errno.ECANCELED)
            disk.remove(tree, itself = false)
            disk.remove(staging, itself = true)
            disk.mkdir(staging, 0x1C0)
            journal.clear()
            remoteRoot = net { s, _ -> s.realpath(remote.ifEmpty { "." }) }.trimEnd('/').ifEmpty { "/" }
            val attr = net { s, _ -> s.stat(remoteRoot) }
            if (!attr.isDir) fail(Errno.ENOTDIR)
            root.attr = attr
            relist(root)
            goal.writeText(settings.target)
            stuck = waiting.filterNot(::restored)
            kept.keep(stuck)
            ready.complete(Unit)
            wakeTimer()
        } catch (t: Throwable) {
            ready.completeExceptionally(t)
            throw t
        }
    }

    private fun restored(i: FolderKept.Item): Boolean = try {
        restore(i)
        true
    } catch (e: Failure) {
        if (!line.isUp) throw e
        log("${i.path} stays aside: errno ${e.errno}")
        stuckBy = e.errno
        false
    }

    /** A file that an earlier mount couldn't upload any more: here again, and on its way. */
    private fun restore(i: FolderKept.Item) {
        fun free(d: Node, name: String): String {
            var n = "$name.conflict-${settings.wall() / 1000}"
            while (d.kids.containsKey(n)) n += "+"
            return n
        }
        var d = root
        for (name in i.path.substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }) {
            if (d !== root) list(d)
            // No folder any more: then one beside it.
            val at = if (d.kids[name]?.attr?.isDir == false) free(d, name) else name
            d = d.kids[at] ?: run {
                mkdir(below(d, at), 0x1C0)
                d.kids[at] ?: fail(Errno.EIO)
            }
        }
        if (d !== root) list(d)
        val called = i.path.substringAfterLast('/')
        val there = d.kids[called]
        val same = there == null || there.attr.isFile && !there.touched
        val name = if (same) called else free(d, called)
        val time = settings.wall() / 1000
        val n = (if (same) there else null) ?: Node(name, d, Attr(0, Attr.FILE or (i.entry.mode ?: 0x180), time, time))
        synchronized(lock) {
            // Against what was there then: changed since, both are kept.
            n.base = if (same) i.entry.base else null
            n.synced = Local(-1, 0, 0)
            n.modeTo = i.entry.mode
            d.kids[name] = n
            touch(n, Saved.SAFE, from = i.file)
            if (disk.rename(kept.pathOf(i), near(n)) != 0) fail(Errno.EIO)
            for ((path, v) in i.entry.left) leftovers.putIfAbsent(far(path), Left(n, v, null))
            noted(n)
        }
        later(n)
    }

    /** Files that aren't on the other machine yet, and how many of them can't get there. */
    data class Unsent(val files: Int, val failed: Int, val errno: Int)

    fun unsent(): Unsent {
        val all = inHand.filter(::dirty)
        val failed = all.filter { it.failed != 0 }
        return Unsent(all.size + stuck.size, failed.size + stuck.size, failed.firstOrNull()?.failed ?: stuckBy)
    }

    /** Something is on its way, or still has to go. */
    val isBusy: Boolean get() = unanswered.get() > 0 || pending.isNotEmpty() || uploads.activeCount > 0

    val lineIsUp: Boolean get() = line.isUp
    val connectError: Throwable? get() = line.error

    enum class Ejected {
        /** Everything is there and nothing is left here. */
        DONE,
        /** A program has a file in it open. */
        IN_USE,
        /** Some changes didn't get there. They stay for the next mount, if it was stopped all the same. */
        UNSENT,
    }

    /**
     * Ends it once what was changed is on the other machine, which takes as
     * long as it takes while something moves, and then deletes the local
     * copies. [anyway]: also with programs in it or changes that didn't get
     * there, after [waitMs] without any progress or [mostMs] in all.
     */
    fun eject(anyway: Boolean, waitMs: Long, mostMs: Long = Long.MAX_VALUE / 4): Ejected {
        if (!ready.isDone || ready.isCompletedExceptionally) {
            stop()
            return Ejected.DONE
        }
        retry()
        val last = now() + mostMs
        var until = now() + waitMs
        var left = -1L
        var swept = false
        var outcome: Ejected
        while (true) {
            val files = inHand.filter(::dirty)
            lookAfter()
            outcome = when {
                unanswered.get() > 0 || pending.isNotEmpty() -> Ejected.UNSENT
                files.isEmpty() -> when {
                    open.isNotEmpty() || inHand.any { disk.writing(near(it)) } -> Ejected.IN_USE
                    inHand.any(::isHeld) -> Ejected.UNSENT
                    else -> Ejected.DONE
                }
                // They go once the programs close them.
                !anyway && files.all { disk.writing(near(it)) } -> Ejected.IN_USE
                else -> Ejected.UNSENT
            }
            if (outcome == Ejected.DONE && !swept) {
                swept = true
                if (halves.isNotEmpty()) runCatching { net(2_000) { s, _ -> sweep(s) } }
                continue
            }
            if (outcome == Ejected.DONE) {
                if (shut()) break
                outcome = Ejected.UNSENT
            }
            val todo = files.sumOf { it.attr.size } * 1000 + files.size + unanswered.get() + sent.get()
            if (todo != left) {
                left = todo
                until = now() + waitMs
            }
            if (outcome == Ejected.IN_USE && !anyway && now() > until - waitMs + IN_USE_MS) return outcome
            if (now() > minOf(until, last)) {
                if (!anyway) return outcome
                break
            }
            Thread.sleep(50)
        }
        away = !anyway
        stop()
        // What a program still writes is for the next mount.
        if (outcome != Ejected.UNSENT && inHand.none { disk.writing(near(it)) || dirty(it) }) {
            val leave = now() + AWAY_MS
            if (!anyway) moveAway()
            disk.remove(tree, itself = false)
            disk.remove(staging, itself = true)
            journal.clear()
            if (stuck.isEmpty()) File(base, "target").delete()
            if (!anyway) Thread.sleep((leave - now()).coerceAtLeast(0))
            away = false
        }
        return outcome
    }

    /** From here on no program changes anything, unless one just has; then false. */
    private fun shut(): Boolean {
        closing = true
        val until = now() + SHUT_MS
        while (changing.get() > 0 && now() < until) Thread.sleep(2)
        if (changing.get() == 0 && unanswered.get() == 0 && pending.isEmpty() && open.isEmpty() &&
            inHand.none { isHeld(it) || disk.writing(near(it)) || dirty(it) }
        ) return true
        closing = false
        return false
    }

    /** Files that nobody said were closed: not every folder can be watched. */
    private fun lookAfter() {
        for (n in inHand) if (n.failed == 0 && n !in pending && n !in sending && !isInUse(n)) later(n)
    }

    /**
     * A file manager that shows the folder goes somewhere else once it hears
     * that the folder is gone and sees that it is. Running programs hold on
     * to the folder itself, so it has to stay the same one.
     */
    private fun moveAway() {
        if (disk.rename(tree, "$staging/away") == 0) disk.rename("$staging/away", tree)
    }

    /** Ends it as it is. What isn't there yet stays for the next [start]. */
    fun stop() {
        stopping = true
        ready.completeExceptionally(Failure(Errno.ENOTCONN))
        line.stop()
        bulk.stop()
        timer.shutdownNow()
        for (p in listOf(uploads, ahead, answers)) p.shutdownNow()
    }

    private fun each(n: Node, f: (Node) -> Unit) {
        f(n)
        for (k in n.kids.values) each(k, f)
    }

    /** [line] is another one from now on. */
    fun networkChanged() {
        line.networkChanged()
        bulk.networkChanged()
        retry()
    }

    /** Uploads that failed, once more. */
    fun retry() {
        for (n in inHand) if (n.failed != 0) later(n)
    }

    private fun log(text: String) = settings.log(text)

    // ---- what happens by itself ----

    private val ticking = java.util.concurrent.atomic.AtomicBoolean()

    /** Something to look after may have come up: a connection, a folder to follow, the distro in front again. */
    fun wakeTimer() {
        if (!stopping && ticking.compareAndSet(false, true)) runCatching { timer.schedule(::tick, settings.tickMs, TimeUnit.MILLISECONDS) }
    }

    private fun tick() {
        ticking.set(false)
        if (stopping) return
        try {
            follow()
            trim()
            lookAfter()
            if (lost.isNotEmpty() && !finding) answers.execute(::findLost)
            val quiet = open.isEmpty() && !isBusy
            if (bulk.isUp && open.isEmpty() && bulk.idleFor > BULK_IDLE_MS) bulk.drop("idle")
            // Made again at the next access. Also saves what keeping it costs the radio.
            if (line.isUp && quiet && line.idleFor > IDLE_MS) line.drop("idle")
        } catch (t: Throwable) {
            log("timer: $t")
        }
        if (line.isUp || lost.isNotEmpty() || (settings.visible() && followed.isNotEmpty()) || inHand.any { (it.parent?.watch ?: 0) < 0 }) wakeTimer()
    }

    /** What changes on the other side doesn't come by itself: folders that programs show are listed again. */
    private fun follow() {
        if (!settings.visible()) return
        val t = now()
        followed.keys.removeIf { it.gone }
        for ((d, f) in followed.entries.sortedByDescending { it.value.next }.take(MAX_FOLLOWED)) {
            if (t < f.next || d.refreshing) continue
            d.refreshing = true
            ahead.execute {
                try {
                    val before = now()
                    val news = before - d.listedAt < FRESH_MS || relist(d)
                    f.every = if (news) FOLLOW_MS else minOf(f.every * 2, FOLLOW_MAX_MS)
                    f.next = now() + f.every
                } catch (_: Failure) {
                    f.next = now() + FOLLOW_MAX_MS
                } finally {
                    d.refreshing = false
                }
            }
        }
    }

    private fun watched(path: String) {
        val d = find(path, follow = true).node?.takeIf { it.attr.isDir } ?: return
        followed[d] = Follow(FOLLOW_MS, now() + FOLLOW_MS)
        wakeTimer()
    }

    /** The oldest local copies go once there is too much of them. */
    private fun trim() {
        if (copies.values.sum() <= settings.cache) return
        var left = copies.values.sum()
        for ((n, size) in copies.entries.sortedBy { it.key.usedAt }) {
            if (left <= settings.cache / 4 * 3) break
            if (n.gone || forgetContents(n)) {
                copies.remove(n)
                left -= size
            }
        }
    }

    /** Programs that have it open keep what they have. */
    private fun forgetContents(n: Node): Boolean {
        if (n.touched || now() - n.usedAt < KEEP_MS) return false
        synchronized(n) {
            synchronized(lock) {
                if (n.gone || n.touched || disk.writing(near(n))) return false
                return hollow(n, near(n))
            }
        }
    }

    // ---- requests ----

    /** Whether [stream] is what a program reads one of these files through, by its name in `/proc`. */
    fun reads(stream: String): Boolean = open.containsKey(stream)

    fun handle(op: Int, flags: Int, args: LongArray, path: String, path2: String): Answer {
        if (op !in CHANGES && !(op == FolderOp.OPEN && args[0].toInt() and (O_ACCMODE or O_CREAT or O_TRUNC) != 0)) return answer(op, flags, args, path, path2)
        while (true) {
            changing.incrementAndGet()
            if (!closing || stopping) break
            changing.decrementAndGet()
            Thread.sleep(2)
        }
        try {
            return answer(op, flags, args, path, path2)
        } finally {
            changing.decrementAndGet()
        }
    }

    private fun answer(op: Int, flags: Int, args: LongArray, path: String, path2: String): Answer = try {
        await()
        if (readOnly && op in CHANGES) fail(Errno.EROFS)
        when (op) {
            FolderOp.PREPARE -> Answer(0, lease(find(path, follow = flags == 0), path))
            FolderOp.OPEN -> Answer(0, pass = open(path, args[0].toInt(), args[1].toInt(), whole = flags and 1 != 0, hollow = args[2] > 0))
            FolderOp.UNLINK -> done { unlink(path, dir = flags and AT_REMOVEDIR != 0) }
            FolderOp.MKDIR -> done { mkdir(path, args[0].toInt()) }
            FolderOp.RENAME -> done { rename(path, path2, flags) }
            FolderOp.SYMLINK -> done { symlink(path, path2) }
            FolderOp.CHMOD -> done { chmod(path, args[0].toInt()) }
            FolderOp.UTIMES -> done { utimes(path, args, noFollow = flags != 0) }
            FolderOp.TRUNCATE -> done { truncate(path, args[0]) }
            FolderOp.STATFS -> Answer(0, statfs())
            FolderOp.FDPATH -> {
                val n = open[path] ?: fail(Errno.EACCES)
                if (args[0] == 1L) Answer(0, pass = stream(n)) else Answer(0, near(n).toByteArray(Charsets.ISO_8859_1))
            }
            FolderOp.CREATE -> done { create(path, args[0].toInt()) }
            FolderOp.READLINK -> Answer(0, (find(path, follow = false).node?.link ?: fail(Errno.EINVAL)).toByteArray(Charsets.ISO_8859_1))
            FolderOp.WATCH -> done { watched(path) }
            else -> Answer(-Errno.ENOSYS)
        }
    } catch (e: Failure) {
        Answer(-e.errno)
    } catch (e: IOException) {
        log("op $op: $e")
        Answer(-Errno.EIO)
    } catch (e: Exception) {
        // Its pools are gone.
        if (stopping) Answer(-Errno.ENOTCONN) else throw e
    }

    private inline fun done(f: () -> Unit): Answer {
        f()
        return Answer(0)
    }

    private fun await() {
        if (stopping) fail(if (away) Errno.ENOENT else Errno.ENOTCONN)
        if (ready.isDone && !ready.isCompletedExceptionally) return
        try {
            ready.get(settings.waitMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            fail(Errno.ETIMEDOUT)
        } catch (_: java.util.concurrent.ExecutionException) {
            fail(Errno.ENOTCONN)
        }
    }

    // ---- the tree ----

    private fun isFresh(d: Node) = now() - d.listedAt < FRESH_MS

    /** Up to [OLD_MS] old it is used as it is while a new listing is fetched; an older one waits for that. */
    private fun list(d: Node) {
        if (isFresh(d) || d.unlistable && now() - d.refusedAt < OLD_MS) return
        if (now() - d.listedAt < OLD_MS) refresh(d) else relist(d)
    }

    private fun refresh(d: Node, then: () -> Unit = {}) {
        if (d.refreshing) return
        d.refreshing = true
        ahead.execute {
            try {
                relist(d)
                then()
            } catch (_: Failure) {
                // Whoever needs it finds out.
            } finally {
                d.refreshing = false
            }
        }
    }

    /** Folders listed ahead that no program has come to yet. */
    private val led = ConcurrentHashMap.newKeySet<Node>()
    /** The folder a program that goes through them came to last, and when. */
    @Volatile private var walker: Node? = null
    @Volatile private var walkedAt = NEVER

    /** A program goes through folder after folder: the next ones are listed ahead, names only. */
    private fun walked(d: Node) {
        val p = d.parent
        val t = now()
        led -= d
        fun streak(n: Node?) = if (n != null && t - n.walkedAt < IN_A_ROW_MS) n.walks else 0
        d.walks = maxOf(streak(p), streak(d)) + 1
        d.walkedAt = t
        if (p == null) return
        p.walks = d.walks
        p.walkedAt = t
        if (d.walks < WALKS) return
        if (t - walkedAt > IN_A_ROW_MS) led.clear()
        walker = d
        walkedAt = t
        lead(d, BELOW_AHEAD)
        // Then what comes after it.
        for (above in generateSequence(p) { it.parent }.take(3)) lead(above, FOLDERS_AHEAD)
    }

    /** Lists old folders in [top] and further down, as long as fewer than [most] are ahead of the program. */
    private fun lead(top: Node, most: Int) {
        var looks = 2_000
        val todo = ArrayDeque(listOf(top))
        while (todo.isNotEmpty()) {
            for (k in todo.removeFirst().kids.values) {
                if (led.size >= most || --looks < 0) return
                if (!k.attr.isDir) continue
                todo += k
                if (now() - k.listedAt <= OLD_MS || k.refreshing || k.unlistable) continue
                led += k
                refresh(k) { if (now() - walkedAt < IN_A_ROW_MS) lead(k, if (generateSequence(k) { it.parent }.any { it === walker }) BELOW_AHEAD else FOLDERS_AHEAD) }
            }
        }
    }

    /** True if anything was different. */
    private fun relist(d: Node): Boolean = synchronized(d) {
        if (isFresh(d) || d.gone) return false
        val t = now()
        val there = try {
            net { s, _ ->
                s.list(far(d)).map { (name, a) -> Triple(name, a, if (a.isLink) s.readlinkLater(far(below(d, name))) else null) }
                    .mapNotNull { (name, a, f) ->
                        try {
                            Seen(name, a, f?.let(s::nameOf))
                        } catch (e: SftpError) {
                            if (e.code == SftpError.NO_SUCH_FILE) null else Seen(name, a, "")
                        }
                    }.also { all -> leads(s, d, all) }
            }
        } catch (e: Failure) {
            when (e.errno) {
                Errno.EACCES -> if (line.isUp) {
                    d.unlistable = true
                    d.refusedAt = t
                } else throw e
                // Gone since its own folder was listed, which finds that out.
                Errno.ENOENT -> if (d === root) throw e else d.listedAt = t
                else -> throw e
            }
            return false
        }
        synchronized(lock) {
            // Deleted while it was being listed.
            if (d.gone) return false
            d.unlistable = false
            val news = merge(d, there, t)
            if (halves.isNotEmpty()) ahead.execute { runCatching { net { s, _ -> sweep(s) } } }
            d.listedAt = t
            d.recent.values.removeIf { it < t - 60_000 }
            if (disk.lstat(near(d))?.sec != d.attr.mtime) disk.utimens(near(d), d.attr.atime, 0, d.attr.mtime, 0)
            news
        }
    }

    /** A name in a folder there. */
    private class Seen(val name: String, val attr: Attr, val link: String?) {
        var leads: String? = null
    }

    /** Where links with `..` after a name lead: that name may be a link too, which only the other machine can follow. */
    private fun leads(s: Sftp, d: Node, all: List<Seen>) {
        for ((l, f) in all.filter { it.link != null && Links.isWinding(it.link) }.map { it to s.realpathLater(far(below(d, it.name))) }) {
            l.leads = try {
                s.nameOf(f)
            } catch (_: SftpError) {
                null
            }
        }
    }

    private fun merge(d: Node, there: List<Seen>, asked: Long): Boolean {
        val at = far(d)
        // Being changed, or changed since the listing was asked for: it says nothing about them.
        fun isNewerHere(name: String) =
            d.busy.containsKey(name) || (d.recent[name] ?: NEVER) >= asked || leftovers.containsKey("$at/$name")
        var news = false
        val seen = HashSet<String>()
        for (l in there) {
            val name = l.name
            val a = l.attr
            if (name.startsWith(UPLOAD)) {
                // TAWC was ended during an upload.
                if (name.startsWith("$UPLOAD${settings.device}-") && name !in uploading) halves += "$at/$name"
                continue
            }
            seen += name
            if (isNewerHere(name)) continue
            val old = d.kids[name]?.attr
            take(d, name, a, l.link, l.leads)
            if (old == null || old.size != a.size || old.mtime != a.mtime || old.mode != a.mode) news = true
        }
        for ((name, n) in d.kids) {
            if (name in seen || isNewerHere(name) || hasWork(n)) continue
            forget(n)
            disk.remove(near(below(d, name)), itself = true)
            news = true
        }
        return news
    }

    /** It, or something in it, has changes that only are here. */
    private fun hasWork(n: Node): Boolean = n.touched && (isHeld(n) || isOurs(n)) || n.kids.values.any(::hasWork)

    /** While [f] changes those names on both sides, no listing says anything about them. */
    private inline fun <T> busy(vararg names: Pair<Node?, String>, f: () -> T): T {
        for ((d, name) in names) d?.busy?.merge(name, 1, Int::plus)
        try {
            return f()
        } finally {
            for ((d, name) in names) {
                changed(d, name)
                d?.busy?.computeIfPresent(name) { _, v -> if (v == 1) null else v - 1 }
            }
        }
    }

    private fun changed(d: Node?, name: String) {
        d?.recent?.set(name, now())
    }

    private fun forget(n: Node) {
        changed(n.parent, n.name)
        n.gone = true
        n.parent?.kids?.remove(n.name, n)
        pending.remove(n)
        copies.remove(n)
        inHand.remove(n)
        led.remove(n)
        if (n.touched) journal.remove(n.path)
        for (k in n.kids.values) forget(k)
    }

    private fun modeOf(a: Attr) = a.mode and 0x1FF or if (a.isDir) 0x1C0 else 0x180

    /** [name] is like that on the other machine: so it is here. */
    private fun take(d: Node, name: String, a: Attr, link: String?, leads: String? = null): Node {
        val old = d.kids[name]
        if (old != null) {
            if (hasWork(old)) return old
            if (old.touched) settled(old)
            val was = old.attr
            val path = near(old)
            if (!isHeld(old) && disk.lstat(path) == null) {
                forget(old)
                return take(d, name, a, link, leads)
            }
            if (was.mode and Attr.FMT == a.mode and Attr.FMT && old.link == link && old.leads == leads) {
                old.attr = a
                val mode = modeOf(was) != modeOf(a)
                when {
                    a.isLink -> {}
                    a.isDir -> {
                        if (mode) disk.chmod(path, modeOf(a))
                        if (was.mtime != a.mtime) disk.utimens(path, a.atime, 0, a.mtime, 0)
                    }
                    was.size == a.size && was.mtime == a.mtime -> if (mode) disk.chmod(path, modeOf(a))
                    else -> {
                        copies.remove(old)
                        hollow(old, path)
                    }
                }
                return old
            }
            forget(old)
            disk.remove(path, itself = true)
        }
        val n = Node(name, d, a)
        n.link = link
        n.leads = leads
        d.kids[name] = n
        val path = near(n)
        when {
            a.isDir -> {
                disk.mkdir(path, modeOf(a))
                disk.utimens(path, a.atime, 0, a.mtime, 0)
            }
            a.isLink -> placeLink(n)
            a.isFile -> hollow(n, path)
            // Sockets, pipes and devices aren't shown.
            else -> d.kids.remove(name)
        }
        return n
    }

    /** Only what it looks like: the contents come when somebody wants them. */
    private fun hollow(n: Node, path: String): Boolean {
        n.have = null
        n.synced = null
        n.partial = false
        val a = n.attr
        return disk.place(stage(), path, a.size, modeOf(a), a.atime, a.mtime) == 0
    }

    private fun placeLink(n: Node) {
        disk.symlink(linkHere(n.parent!!.depth, n), near(n))
        disk.utimens(near(n), n.attr.atime, 0, n.attr.mtime, 0)
    }

    /**
     * What a link in a folder [depth] levels down looks like here. One that
     * leaves the folder leads nowhere: it must not reach Android's files.
     */
    private fun linkHere(depth: Int, n: Node): String = Links.here(remoteRoot, depth, n.leads ?: n.link.orEmpty())

    /** [node] null: no such name; [dir], the folder it is or would be in, null: that is missing too. */
    private class Found(val node: Node?, val dir: Node?, val name: String)

    private fun find(path: String, follow: Boolean): Found {
        fun parts(p: String) = p.split('/').filter { it.isNotEmpty() && it != "." }
        var todo = ArrayDeque(parts(path))
        var at = root
        var links = 0
        while (true) {
            val name = todo.removeFirstOrNull() ?: return Found(at, at.parent, at.name)
            if (name == "..") {
                at = at.parent ?: root
                continue
            }
            if (!at.attr.isDir) fail(Errno.ENOTDIR)
            list(at)
            val n = at.kids[name] ?: (if (at.unlistable) ask(at, name) else null)
                ?: return Found(null, if (todo.isEmpty()) at else null, name)
            if (n.attr.isLink && (follow || todo.isNotEmpty())) {
                val to = linkHere(at.depth, n)
                if (++links > 40 || to.startsWith("/")) return Found(null, null, name)
                todo = ArrayDeque(parts(to) + todo)
                continue
            }
            if (todo.isEmpty()) return Found(n, at, name)
            at = n
        }
    }

    /** One name in a folder that can't be listed. */
    private fun ask(d: Node, name: String): Node? {
        val path = far(below(d, name))
        return try {
            val a = net { s, _ -> s.lstat(path) }
            val seen = Seen(name, a, if (a.isLink) net { s, _ -> s.nameOf(s.readlinkLater(path)) } else null)
            net { s, _ -> leads(s, d, listOf(seen)) }
            synchronized(lock) { take(d, name, a, seen.link, seen.leads) }
        } catch (e: Failure) {
            if (e.errno == Errno.ENOENT) null else throw e
        }
    }

    /**
     * For how long (ms) tawcroot needn't ask again about what is in the same
     * folder, and whether that is without links. Only if [path] led through
     * none itself.
     */
    private fun lease(f: Found, path: String): ByteArray? {
        val d = f.dir ?: return null
        if (d.path != path.substringBeforeLast('/', "") || d.unlistable || d.gone) return null
        val oldest = generateSequence(d) { it.parent }.minOf { it.listedAt }
        val ms = minOf(oldest + OLD_MS - now(), FRESH_MS)
        return ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
            .putLong(ms).putLong(if (d.kids.values.none { it.attr.isLink }) 1 else 0).array()
    }

    // ---- contents ----

    private fun local(n: Node) = disk.lstat(near(n))?.let { Local(it.size, it.sec, it.nsec) }
    private fun dirty(n: Node): Boolean {
        if (!n.touched) return false
        val s = disk.lstat(near(n)) ?: return false
        // Never what only has the size of the contents.
        return !s.hollow && Local(s.size, s.sec, s.nsec) != n.synced
    }
    private fun version(a: Attr) = Version(a.size, a.mtime)
    private fun has(n: Node) = n.attr.size == 0L || n.have == version(n.attr)
    /** The local copy is ahead, or about to be. In this order: a program that closes it in between has changed it before. */
    private fun isOurs(n: Node) = n.touched && (disk.writing(near(n)) || dirty(n))
    private fun isHeld(n: Node) = now() < n.heldUntil
    private fun isInUse(n: Node) = isHeld(n) || disk.writing(near(n))

    private fun touch(n: Node, saved: Saved = Saved.OPEN, from: String? = null) {
        n.saved = saved
        n.touched = true
        inHand += n
        noted(n, from)
    }

    private fun noted(n: Node, from: String? = null) {
        val left = if (leftovers.isEmpty()) emptyMap() else leftovers.entries.filter { it.value.node === n }
            .associate { it.key.removePrefix(remoteRoot).trimStart('/') to it.value.base }
        journal.put(n.path, FolderJournal.Entry(n.base, n.synced, n.modeTo, from, saved = n.saved, left = left))
    }

    /** It will wait for a while: then it should outlive a power cut. */
    private fun secure(n: Node) {
        synchronized(n) {
            if (n.gone || !n.touched || n.saved == Saved.SAFE || isInUse(n)) return
            if (disk.sync(near(n)) != 0) return
            n.saved = Saved.SAFE
            noted(n)
        }
        journal.sync()
    }

    private fun settled(n: Node) {
        // First: with an entry left the next mount would take what comes here later for a change.
        if (!n.gone) journal.remove(n.path)
        n.touched = false
        n.failed = 0
        inHand.remove(n)
    }

    /** Nothing is left to do for it, unless a program still has it or is just about to. */
    private fun settle(n: Node) {
        synchronized(n) { synchronized(lock) { if (n.touched && !n.gone && !isHeld(n) && !isOurs(n)) settled(n) } }
    }

    private fun copied(n: Node) {
        n.usedAt = now()
        if (n.attr.size > 0) copies[n] = n.attr.size
        if (copies.size % 64 == 0) wakeTimer()
    }

    /** When [recheck] last had to ask, for [inARow]. */
    private val checks = ArrayDeque<Long>()

    /** Programs open one file after the other, in whatever folders. */
    private fun inARow(t: Long): Boolean = synchronized(checks) {
        while (checks.isNotEmpty() && t - checks.first() > IN_A_ROW_MS) checks.removeFirst()
        checks.size >= CHECKS_IN_A_ROW
    }

    /**
     * The listing may be a while old: look again before the contents are
     * used. For many files in a row, a listing that is good enough to be
     * shown will do, unless the file is to be written ([strict]).
     */
    private fun recheck(n: Node, strict: Boolean = false) {
        val d = n.parent ?: return
        if (isFresh(d) || n.touched || now() - n.checkedAt < FRESH_MS) return
        val t = now()
        if (!strict && t - d.listedAt < OLD_MS && inARow(t)) return refresh(d)
        synchronized(checks) { checks.add(t) }
        val a = try {
            net { s, _ -> s.lstat(far(n)) }
        } catch (e: Failure) {
            if (e.errno == Errno.ENOENT) {
                d.listedAt = NEVER
                list(d)
            }
            throw e
        }
        synchronized(lock) {
            if (!n.gone && d.kids[n.name] === n && !d.busy.containsKey(n.name) && (d.recent[n.name] ?: NEVER) < t) take(d, n.name, a, n.link)
        }
        n.checkedAt = now()
    }

    /** A program reads one small file after the other: a few of the next ones are fetched ahead. */
    private fun readOn(n: Node) {
        val d = n.parent ?: return
        val t = now()
        if (t - d.readAt > FRESH_MS) d.reads = 0
        d.readAt = t
        if (++d.reads < 3) return
        val small = d.kids.values
            .filter { it.attr.isFile && it.attr.size in 1..SMALL && !it.touched && !has(it) && it !== n }.sortedBy { it.name }
        for (k in (small.filter { it.name > n.name } + small).distinct().take(FILES_AHEAD)) {
            if (k.ahead) continue
            k.ahead = true
            ahead.execute {
                try {
                    if (!stopping && !k.gone) fetchChecked(k)
                } catch (_: Failure) {
                    // Whoever opens it finds out.
                } catch (t: IOException) {
                    log("ahead: $t")
                } finally {
                    k.ahead = false
                }
            }
        }
    }

    /** Looks and opens in one round trip. Changed over there meanwhile: the slow way. */
    private fun fetchChecked(n: Node) {
        if (fetch(n, check = true)) return
        recheck(n)
        fetch(n)
    }

    /**
     * Gets the contents into the local copy itself: another file in its
     * place would upset programs that have looked at it before. False: with
     * [check], it isn't the version that is known.
     */
    private fun fetch(n: Node, check: Boolean = false): Boolean = synchronized(n) {
        // What a program is just about to empty isn't written over: it may be quicker.
        while (n.emptied && isHeld(n) && !isOurs(n)) Thread.sleep(2)
        for (again in 1..FETCHES) {
            if (n.gone || has(n) || isOurs(n)) return true
            val a = n.attr
            val t = now()
            val path = near(n)
            disk.chmod(path, modeOf(a))
            var end: Attr? = null
            val ok = transfer(a.size) { s, _ ->
                val (look, opening) = s.together { (if (check) s.lstatLater(far(n)) else null) to s.openLater(far(n), Sftp.O_READ) }
                if (look != null) {
                    val same = try {
                        s.attrOf(look).let { it.isFile && version(it) == version(a) }
                    } catch (_: SftpError) {
                        false
                    }
                    if (!same) {
                        runCatching { s.closeQuietly(s.handleOf(opening)) }
                        return@transfer false
                    }
                }
                val handle = s.handleOf(opening)
                try {
                    n.partial = true
                    // Not the end of what was in it before.
                    if (disk.lstat(path)?.size != a.size) disk.truncate(path, a.size).let { if (it < 0) fail(-it) }
                    disk.write(path).use { out ->
                        end = download(s, handle, a.size) {
                            if (n.gone) fail(Errno.ENOENT)
                            out.write(it)
                        }
                    }
                } finally {
                    s.closeQuietly(handle)
                }
                true
            }
            if (!ok) return false
            val now = end
            if (now != null && now.size < a.size && again == FETCHES) fail(Errno.EIO)
            if (now != null && version(now) != version(a) && again < FETCHES) {
                // Written there while it was read: half of it may be from before.
                synchronized(lock) { if (!n.gone) take(n.parent!!, n.name, now, null) }
                continue
            }
            synchronized(lock) {
                // A listing brought another version meanwhile: then it is hollow again.
                if (!n.gone && version(n.attr) == version(a)) {
                    disk.utimens(path, a.atime, 0, a.mtime, 0)
                    n.partial = false
                    n.have = version(a)
                    n.synced = local(n)
                }
            }
            if (has(n)) {
                if (check) n.checkedAt = t
                copied(n)
            }
        }
        true
    }

    /** What the file is like once all of it was read, null if the other machine doesn't say. */
    private fun download(s: Sftp, handle: ByteArray, size: Long, write: (ByteArray) -> Unit): Attr? {
        val chunk = s.chunk.toLong()
        fun length(at: Long) = minOf(chunk, size - at).toInt()
        val asked = ArrayDeque<CompletableFuture<Sftp.Reply>>()
        var end: CompletableFuture<Sftp.Reply>? = null
        var next = 0L
        var at = 0L
        while (at < size) {
            s.together {
                while (next < size && asked.size < WINDOW) {
                    asked += s.readLater(handle, next, length(next))
                    next += chunk
                }
                if (next >= size && end == null) end = s.fstatLater(handle)
            }
            val want = length(at)
            var got = 0
            while (got < want) {
                val b = s.dataOf(if (got == 0) asked.removeFirst() else s.readLater(handle, at + got, want - got))
                if (b == null || b.isEmpty()) return s.attrOf(s.fstatLater(handle)).takeIf { it.size < size } ?: fail(Errno.EIO)
                if (b.size < want) s.gaveOnly(b.size)
                try {
                    write(b)
                } catch (e: IOException) {
                    log("local copy: $e")
                    fail(Errno.ENOSPC)
                }
                got += b.size
            }
            at += want
        }
        return try {
            end?.let(s::attrOf)
        } catch (_: SftpError) {
            null
        }
    }

    private fun watch(d: Node) = synchronized(lock) {
        if (d.watch >= 0) return
        d.watch = disk.watch(near(d))
        // Without one the timer looks.
        if (d.watch >= 0) watches[d.watch] = d else wakeTimer()
    }

    /** A program closed [name] after writing, in the folder that [FolderDisk.watch] gave [watch] for. */
    fun closed(watch: Int, name: String) {
        if (watch < 0) return inHand.forEach(::later)
        val n = watches[watch]?.kids?.get(name) ?: return
        if (n.touched) {
            // What it was held for has come, or comes before the upload begins.
            n.heldUntil = minOf(n.heldUntil, now() + settings.pauseMs / 4 * 3)
            later(n)
        } else if (n.attr.isFile && !stopping) uploads.execute { noticed(n) }
    }

    /**
     * A program closed it after writing without having asked, or so long
     * after it asked that it was forgotten: one that was stopped meanwhile.
     */
    private fun noticed(n: Node) {
        synchronized(n) {
            synchronized(lock) {
                if (n.gone || n.touched || n.partial) return
                val now = local(n) ?: return
                if (now == (n.synced ?: Local(n.attr.size, n.attr.mtime, 0))) return
                log("${n.name} was written without a question")
                // Into a hollow one: then nobody knows what it was made on, and it gets a name of its own.
                n.base = n.have ?: Version.UNKNOWN
                disk.utimens(near(n), n.attr.atime, 0, 0, FolderDisk.OMIT_NS)
                n.synced = Local(-1, 0, 0)
                touch(n)
            }
        }
        later(n)
    }

    /** What to tell the program: [passed], or that the local file is right. */
    private class Opened(val passed: FolderStreams.Passed? = null)

    private fun open(path: String, flags: Int, mode: Int, whole: Boolean, hollow: Boolean): FolderStreams.Passed? {
        if (path.length - path.lastIndexOf('/') - 1 > 255) fail(Errno.ENAMETOOLONG)
        // Again when something happened to the file meanwhile.
        repeat(OPENS) { i -> openOnce(path, flags, mode, whole, hollow, last = i == OPENS - 1)?.let { return it.passed } }
        fail(Errno.EBUSY)
    }

    private fun openOnce(path: String, flags: Int, mode: Int, whole: Boolean, hollow: Boolean, last: Boolean): Opened? {
        val create = flags and O_CREAT != 0
        val exclusive = create && flags and O_EXCL != 0
        val found = find(path, follow = flags and settings.noFollow == 0 && !exclusive)
        val n = found.node
        if (n == null) {
            if (create && found.dir != null) {
                if (readOnly) fail(Errno.EROFS)
                try {
                    made(found.dir, found.name, mode)
                } catch (e: Failure) {
                    // Somebody else may have made one since the folder was listed.
                    if (e.errno != Errno.EEXIST && e.errno != Errno.EIO || exclusive || last) throw e
                    return null
                }
            }
            return Opened()
        }
        if (exclusive || flags and O_PATH != 0 || n.attr.isLink) return Opened()
        if (n.attr.isDir) {
            list(n)
            if (n.unlistable) fail(Errno.EACCES)
            walked(n)
            return Opened()
        }
        n.usedAt = now()
        if (hollow) wasHollow(n)
        val empty = flags and O_TRUNC != 0
        if (flags and O_ACCMODE == 0 && !empty) return openToRead(n, whole)
        if (readOnly) fail(Errno.EROFS)
        recheck(n, strict = true)
        // May it be written?
        if (!n.touched) net { s, _ -> s.closeQuietly(s.open(far(n), Sftp.O_WRITE)) }
        val d = n.parent ?: return null
        watch(d)
        own(n) {
            if (!empty) fetch(n)
            synchronized(lock) {
                if (stopping) fail(Errno.ENOTCONN)
                val here = has(n) || isOurs(n)
                if (n.gone || !here && !empty) return null
                if (!n.touched) n.base = version(n.attr)
                if (n.synced == null) n.synced = local(n)
                n.emptied = empty && !here
                // The mark would stay on what the program writes.
                if (n.emptied) disk.utimens(near(n), n.attr.atime, 0, 0, FolderDisk.OMIT_NS)
                // Until the program has opened it nothing else says that it is being written.
                n.heldUntil = now() + HELD_MS
                touch(n)
            }
        }
        return Opened()
    }

    /** A program found it marked as hollow, whatever is known here. */
    private fun wasHollow(n: Node) {
        synchronized(n) {
            synchronized(lock) {
                if (n.gone || n.attr.size == 0L) return
                if (isOurs(n)) disk.utimens(near(n), n.attr.atime, 0, 0, FolderDisk.OMIT_NS)
                else if (disk.lstat(near(n))?.hollow == true) n.have = null
            }
        }
    }

    private fun openToRead(n: Node, whole: Boolean): Opened? {
        if (!n.touched && n.attr.size <= settings.whole) {
            readOn(n)
            if (!isFresh(n.parent!!)) synchronized(n) {
                if (!has(n)) {
                    fetchChecked(n)
                    return if (n.gone) null else Opened()
                }
            }
        }
        recheck(n)
        if (n.gone) return null
        if (has(n) || isOurs(n)) return Opened()
        if (!whole && n.attr.size > settings.whole) return Opened(stream(n))
        fetch(n)
        return if (n.gone) null else Opened()
    }

    /** A new file [name] over there. The local one is the program's own to make. */
    private fun made(d: Node, name: String, mode: Int): Node {
        val path = far(below(d, name))
        val perms = mode and NEW_MODE
        val time = settings.wall() / 1000
        val n = Node(name, d, Attr(0, Attr.FILE or perms, time, time))
        watch(d)
        n.synced = Local(-1, 0, 0)
        n.heldUntil = now() + 60_000
        busy(d to name) {
            val left = synchronized(lock) {
                if (stopping) fail(Errno.ENOTCONN)
                if (d.kids.containsKey(name)) fail(Errno.EEXIST)
                d.kids[name] = n
                // Still there from a file that was renamed here before its upload: this one takes its place.
                leftovers.remove(path).also {
                    n.base = it?.base
                    n.ours = it?.ours
                    if (it != null) n.modeTo = perms
                    touch(n)
                }
            }
            try {
                quick(d, "create", listOf(path), ask = { s, _ -> s.openLater(path, Sftp.O_WRITE or Sftp.O_CREATE or if (left != null) 0 else Sftp.O_EXCLUSIVE, perms) }) { s, f, again ->
                    try {
                        s.closeQuietly(s.handleOf(f))
                    } catch (e: SftpError) {
                        if (!again || e.code != SftpError.FAILURE) throw e
                    }
                }
            } catch (e: Failure) {
                forget(n)
                d.listedAt = NEVER
                throw e
            }
            n.heldUntil = now() + 2 * HELD_MS
        }
        return n
    }

    private fun create(path: String, mode: Int) {
        val found = find(path, follow = false)
        if (found.node != null) fail(Errno.EEXIST)
        val n = made(found.dir ?: fail(Errno.ENOENT), found.name, mode)
        synchronized(lock) {
            disk.place(stage(), near(n), 0, modeOf(n.attr), n.attr.atime, n.attr.mtime)
            n.synced = local(n)
            settled(n)
        }
    }

    // ---- uploads ----

    private val sent = AtomicLong()

    private fun later(n: Node) = later(n, settings.pauseMs)
    private fun later(n: Node, ms: Long) {
        if (!pending.add(n)) return
        runCatching {
            timer.schedule({
                uploads.execute {
                    pending.remove(n)
                    send(n)
                }
            }, ms, TimeUnit.MILLISECONDS)
        }.onFailure { pending.remove(n) }
    }

    private fun send(n: Node) {
        sending += n
        try {
            if (!line.isUp && dirty(n)) {
                // Out here, where no program waits for what is locked.
                secure(n)
                net(UPLOAD_WAIT_MS) { _, _ -> }
            }
            var found = false
            while (!n.gone && !stopping && !isInUse(n) && dirty(n)) {
                try {
                    upload(n)
                } catch (e: Failure) {
                    if (e.errno != Errno.ENOENT || n.gone || found) throw e
                    // Its folder is gone there.
                    found = true
                    makeFolders(n)
                }
            }
            if (stopping || n.gone) return
            // Open: its end is heard of.
            if (isHeld(n)) later(n, n.heldUntil - now() + 10) else settle(n)
        } catch (e: Yield) {
            later(n, HELD_MS)
        } catch (e: Failure) {
            if (stopping || n.gone) return
            val before = n.failed
            n.failed = e.errno
            if (before == 0) secure(n)
            log("upload failed: errno ${e.errno}")
            if (e.errno == Errno.ETIMEDOUT) later(n, UPLOAD_AGAIN_MS) else if (!line.isUp) later(n, UPLOAD_REFUSED_MS)
            else if (before != e.errno) settings.failed(n.name, e.errno)
        } catch (e: Exception) {
            if (stopping || n.gone) return
            n.failed = Errno.EIO
            log("upload failed: $e")
        } finally {
            sending -= n
        }
    }

    private fun makeFolders(n: Node) {
        for (d in generateSequence(n.parent) { it.parent }.toList().reversed().drop(1)) net { s, _ ->
            // Most of them are there; whether all are now is for the upload to find out.
            runCatching { s.check(s.mkdirLater(far(d), modeOf(d.attr))) }.onFailure { if (it !is SftpError) throw it }
        }
    }

    /** [force]: also while a program writes it, as far as it got. */
    private fun upload(n: Node, force: Boolean = false) = moves.read { busy(n.parent to n.name) { synchronized(n) { uploadNow(n, force) } } }

    /** Whether nobody else touched what is [there]: it is what the changes here were made on ([base]), or came from here ([ours]). */
    private fun isExpected(there: Attr?, base: Version?, ours: Version?): Boolean {
        if (there == null) return true
        if (!there.isFile) return false
        val v = version(there)
        return v == base || v == ours || base == Version.HALF || base == null && there.size == 0L
    }

    /** Two changes within one tick of the clock look like one: waits until the last one is over. */
    private fun calm(path: String): FolderDisk.Stat? {
        repeat(10) {
            val s = disk.lstat(path) ?: return null
            val age = settings.wall() - s.sec * 1000 - s.nsec / 1_000_000
            if (age !in 0..TICK_MS) return s
            Thread.sleep(TICK_MS + 1 - age)
        }
        return disk.lstat(path)
    }

    private fun uploadNow(n: Node, force: Boolean) {
        if (n.gone || !force && isInUse(n)) return
        val path = near(n)
        val stat = calm(path) ?: return
        val copy = Local(stat.size, stat.sec, stat.nsec)
        if (copy == n.synced || stat.hollow) return
        if (n.saved == Saved.OPEN && !force) {
            n.saved = Saved.CLOSED
            noted(n)
        }
        val goal = far(n)
        // On the small line, so that what was asked for there before is done.
        val there = net { s, _ -> s.lookOf(s.lstatLater(goal)) }
        val mine = Version(copy.size, copy.sec)
        val expected = isExpected(there, n.base, n.ours) || there?.let(::version) == mine
        if (expected && there != null && n.base != null && n.base != Version.HALF && version(there) != n.base) {
            // An earlier upload got there, but not the answer.
            n.base = version(there)
            noted(n)
        }
        val mode = n.modeTo ?: if (expected && there != null && n.base != null) there.mode and 0xFFF else stat.mode and 0x1FF
        var theirs: Attr? = null
        /** The name it gets, by what is there by then. */
        fun name(now: Attr?): String {
            if (expected && (now == null || there?.let(::version) == version(now) || mine == version(now))) return goal
            // Somebody else's change since then: both are kept.
            theirs = now
            return "$goal.conflict-${settings.wall() / 1000}"
        }
        // In the place of nothing it may go there without a look at how the transfer went.
        val onlyNew = expected && (there == null || there.size == 0L && n.base == null)
        n.ours = mine
        val put = transfer(copy.size) { s, again -> put(s, n, path, copy, mode, quick = onlyNew && !again, yields = !force && n.yields < MAX_YIELDS, name = ::name) }
        if (n.gone) return
        val a = net { s, _ ->
            sweep(s)
            s.lstat(put.name)
        }
        if (put.name == goal && a.size != put.bytes) {
            // Somebody else's again already, or it isn't all there. Next time it gets a name of its own.
            log("not what was sent: ${a.size} bytes instead of ${put.bytes}")
            n.ours = null
            n.base = Version.UNKNOWN
            return noted(n)
        }
        dropLeft(n)
        n.modeTo = null
        n.failed = 0
        n.yields = 0
        if (put.name != goal) return conflicted(n, copy, theirs, put.name)
        synchronized(lock) {
            n.synced = copy
            n.attr = a
            n.base = version(a)
            n.ours = null
            n.have = version(a)
        }
        noted(n)
        copied(n)
    }

    /** What is here went to [other] there, since the name of [n] has somebody else's contents: [theirs]. */
    private fun conflicted(n: Node, copy: Local, theirs: Attr?, other: String) {
        log("changed on both sides")
        synchronized(lock) {
            n.ours = null
            n.synced = copy
            n.parent?.listedAt = NEVER
            // While a program goes on writing it, the next one is a conflict as well.
            if (n.gone || isInUse(n) || dirty(n)) n.have = null else {
                // From now on it is theirs here too: whoever saves it next has seen it, or could have.
                if (theirs?.isFile == true) n.attr = theirs
                hollow(n, near(n))
                settled(n)
            }
        }
        if (n.touched) noted(n)
        settings.conflict(n.name, other.substringAfterLast('/'))
    }

    /** What it was called there until now goes, unless somebody else changed it. */
    private fun dropLeft(n: Node) {
        val mine = leftovers.entries.filter { it.value.node === n }.map { it.key to it.value }
        if (mine.isEmpty()) return
        val there = net { s, _ -> mine.map { s.lstatLater(it.first) }.map(s::lookOf) }
        for ((i, m) in mine.withIndex()) {
            val (name, left) = m
            if (!leftovers.remove(name, left)) continue
            val a = there[i] ?: continue
            if (isExpected(a, left.base, left.ours)) tellLater(Change(n.parent ?: root, "delete", listOf(name), { s, _ -> s.removeLater(name) }, ::goneBy))
        }
    }

    /** The name it has in the end, and how much was sent. */
    private class Put(val name: String, val bytes: Long)

    /** Under another name first, so that nobody sees half a file. */
    private fun put(s: Sftp, n: Node, path: String, copy: Local, mode: Int, quick: Boolean, yields: Boolean, name: (Attr?) -> String): Put {
        val goal = far(n)
        val half = "$UPLOAD${settings.device}-${numbers.incrementAndGet()}-${System.nanoTime().toString(36)}"
        val at = "${far(n.parent!!).trimEnd('/')}/$half"
        uploading += half
        uploading += half + OLD
        try {
            val handle = try {
                s.open(at, Sftp.O_WRITE or Sftp.O_CREATE or Sftp.O_EXCLUSIVE, 0x180)
            } catch (e: SftpError) {
                // The folder takes no new names, but the file itself may be written.
                if (e.code != SftpError.PERMISSION_DENIED) throw e
                null
            }
            if (handle != null) return put(s, n, path, copy, mode, handle, at, quick, yields, name)
            // Half of it is ours, from before the connection was lost.
            if (n.base != Version.HALF && name(s.lookOf(s.lstatLater(goal))) != goal) throw SftpError(SftpError.PERMISSION_DENIED, "changed on both sides")
            val may = s.open(goal, Sftp.O_WRITE or Sftp.O_CREATE)
            // From here on it is anything between the two.
            n.base = Version.HALF
            noted(n)
            val whole = s.open(goal, Sftp.O_WRITE or Sftp.O_TRUNCATE)
            s.closeQuietly(may)
            return put(s, n, path, copy, mode, whole, goal, quick = false, yields = false, name = null)
        } catch (e: SftpLost) {
            halves += at
            throw e
        } finally {
            uploading -= half
            uploading -= half + OLD
        }
    }

    /** What is left of uploads that broke off. */
    private fun sweep(s: Sftp) {
        for ((name, f) in halves.map { it to s.removeLater(it) }) {
            try {
                s.check(f)
            } catch (e: SftpError) {
                if (e.code != SftpError.NO_SUCH_FILE) continue
            }
            halves -= name
        }
    }

    /** Fills the open file [at], which then gets its [name]; null: it has it already. */
    private fun put(s: Sftp, n: Node, path: String, copy: Local, mode: Int, handle: ByteArray, at: String, quick: Boolean, yields: Boolean, name: ((Attr?) -> String)?): Put {
        val goal = far(n)
        val asked = ArrayDeque<CompletableFuture<Sftp.Reply>>()
        var offset = 0L
        try {
            disk.read(path).use { input ->
                val b = ByteArray(s.chunk.toLong().coerceIn(1, maxOf(copy.size, 1)).toInt())
                // No more than it had when this began: what is added meanwhile comes with the next one.
                while (offset < copy.size) {
                    if (n.gone) throw SftpError(SftpError.FAILURE, "deleted meanwhile")
                    if (yields && offset > 0 && (n.wanted.get() > 0 || movers.get() > 0)) throw Yield()
                    val k = input.readNBytes(b, 0, minOf(b.size.toLong(), copy.size - offset).toInt())
                    if (k == 0) break
                    asked += s.writeLater(handle, offset, b, k)
                    offset += k
                    sent.addAndGet(k.toLong())
                    if (asked.size >= WINDOW) s.check(asked.removeFirst())
                }
            }
            val set = s.fsetstatLater(handle, mode, copy.sec, copy.sec)
            asked += s.closeLater(handle)
            if (quick && s.replaces && copy.size <= s.chunk) {
                val renamed = s.renameLater(at, goal)
                var wrong: SftpError? = null
                while (asked.isNotEmpty()) try {
                    s.check(asked.removeFirst())
                } catch (e: SftpError) {
                    wrong = wrong ?: e
                }
                s.check(renamed)
                if (wrong != null) {
                    n.base = Version.HALF
                    noted(n)
                    throw wrong
                }
                return Put(goal, offset)
            }
            val now = if (name != null) s.lstatLater(goal) else null
            while (asked.isNotEmpty()) s.check(asked.removeFirst())
            // Not every server can do that, and the contents are more important.
            try {
                s.check(set)
            } catch (e: SftpError) {
                log("mode and date: ${e.message}")
            }
            if (now == null || name == null) return Put(goal, offset)
            val end = name(s.lookOf(now))
            s.replace(at, end, at + OLD)
            return Put(end, offset)
        } catch (e: Yield) {
            n.yields++
            s.closeQuietly(handle)
            s.removeLater(at)
            throw e
        } catch (e: SftpError) {
            for (f in asked) runCatching { s.check(f) }
            s.closeQuietly(handle)
            if (name != null) runCatching { s.check(s.removeLater(at)) }
            if (!n.gone) throw e
            return Put(goal, offset)
        }
    }

    // ---- changes ----

    private fun allows(d: Node): Boolean {
        val t = now()
        var at = d
        while (t - at.allowedAt > ALLOWED_MS) {
            val p = at.parent ?: return false
            if (d.refuses || p.attr.mode != d.attr.mode || p.attr.owner == null || p.attr.owner != d.attr.owner) return false
            at = p
        }
        return true
    }

    /**
     * The other machine does things in the order they are sent. Once it has
     * allowed one change in a folder, the next ones are only sent ([ask]),
     * also those in folders below with the same owner and mode; should one
     * fail after all ([check]), the folder is listed again.
     */
    private fun quick(
        d: Node,
        what: String,
        paths: List<String>,
        ask: (Sftp, again: Boolean) -> CompletableFuture<Sftp.Reply>,
        check: (Sftp, CompletableFuture<Sftp.Reply>, again: Boolean) -> Unit,
    ) {
        if (!allows(d)) {
            net { s, again -> check(s, ask(s, again), again) }
            d.allowedAt = now()
            return
        }
        d.allowedAt = now()
        tellLater(Change(d, what, paths, ask, check))
    }

    /** What to do there, without waiting for the answer. */
    private class Change(
        val folder: Node,
        val what: String,
        /** Names there that it is about. */
        val paths: List<String>,
        val ask: (Sftp, again: Boolean) -> CompletableFuture<Sftp.Reply>,
        val check: (Sftp, CompletableFuture<Sftp.Reply>, again: Boolean) -> Unit,
    ) {
        val done = CompletableFuture<Unit>()

        fun isAbout(path: String) = paths.any { it == path || it.startsWith("$path/") || path.startsWith("$it/") }
    }

    /** Without an answer yet. */
    private val flying = ConcurrentHashMap.newKeySet<Change>()

    /**
     * Waits for the answers to changes that have to do with [paths]. Sent
     * again after a lost connection, they would hit what has those names by
     * then: `rm b; mv a b` would delete what was `a`.
     */
    private fun answered(vararg paths: String) {
        val until = now() + settings.waitMs
        for (c in flying) if (paths.any(c::isAbout)) try {
            c.done.get(maxOf(1, until - now()), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            fail(Errno.ETIMEDOUT)
        }
    }

    private val order = AtomicLong()
    /** Changes whose answer was lost with the connection, in the order they were sent. */
    private val lost = ConcurrentSkipListMap<Long, Change>()

    private fun tellLater(c: Change) {
        unanswered.incrementAndGet()
        flying += c
        try {
            net { s, again -> hear(order.incrementAndGet(), c, s, c.ask(s, again), again) }
        } catch (t: Throwable) {
            over(c)
            throw t
        }
    }

    private fun hear(number: Long, c: Change, s: Sftp, f: CompletableFuture<Sftp.Reply>, again: Boolean) {
        f.whenComplete { _, gone ->
            if (gone != null) lost[number] = c
            val next = Runnable { if (gone != null) findLost() else ended(c) { c.check(s, f, again) } }
            runCatching { answers.execute(next) }.onFailure { over(c) }
        }
    }

    private fun over(c: Change) {
        flying -= c
        unanswered.decrementAndGet()
        c.done.complete(Unit)
    }

    private fun ended(c: Change, look: () -> Unit) {
        try {
            look()
        } catch (t: Throwable) {
            log("${c.what} failed: ${t.message}")
            c.folder.listedAt = NEVER
            c.folder.allowedAt = NEVER
            c.folder.refuses = true
        } finally {
            over(c)
        }
    }

    /**
     * The other machine may have done them or not. In their order, and before
     * anything that is asked for from now on: a file that was deleted and
     * made again must not be deleted once more.
     */
    private fun repeatLost(s: Sftp) {
        if (lost.isEmpty()) return
        synchronized(lost) {
            while (true) {
                val (number, c) = lost.firstEntry() ?: return
                val f = c.ask(s, true)
                lost.remove(number)
                hear(number, c, s, f, again = true)
            }
        }
    }

    @Volatile private var finding = false

    /** Nothing else may come that makes a new connection. Without one they wait for the next. */
    private fun findLost() {
        if (lost.isEmpty() || stopping) return
        finding = true
        try {
            net(UPLOAD_WAIT_MS) { _, _ -> }
        } catch (_: Failure) {
            wakeTimer()
        } finally {
            finding = false
        }
    }

    private fun tell(n: Node, what: String, ask: (Sftp) -> CompletableFuture<Sftp.Reply>) =
        quick(n.parent ?: n, what, listOf(far(n)), { s, _ -> ask(s) }) { s, f, _ -> s.check(f) }

    /** Gone is gone. */
    private fun goneBy(s: Sftp, f: CompletableFuture<Sftp.Reply>, again: Boolean) {
        try {
            s.check(f)
        } catch (e: SftpError) {
            if (e.code != SftpError.NO_SUCH_FILE) throw e
        }
    }

    private fun unlink(path: String, dir: Boolean) {
        val n = find(path, follow = false).node ?: fail(Errno.ENOENT)
        val d = n.parent ?: fail(Errno.EBUSY)
        busy(d to n.name) {
            if (dir && !n.attr.isDir) fail(Errno.ENOTDIR)
            if (!dir && n.attr.isDir) fail(Errno.EISDIR)
            if (dir) {
                list(n)
                if (n.kids.isNotEmpty()) fail(Errno.ENOTEMPTY)
                leave(n)
            }
            // A running upload ends at once.
            n.gone = true
            val at = far(n)
            val extra = leftovers.entries.filter { it.value.node === n }.map { it.key }
            extra.forEach(leftovers::remove)
            try {
                // One more listing of a folder needn't be waited for.
                synchronized(if (dir) Any() else n) {
                    quick(d, "delete", extra + at, ask = { s, _ ->
                        extra.forEach(s::removeLater)
                        if (dir) s.rmdirLater(at) else s.removeLater(at)
                    }, ::goneBy)
                }
            } catch (t: Throwable) {
                n.gone = false
                if (n.touched) later(n)
                throw t
            }
            synchronized(lock) {
                val here = near(n)
                forget(n)
                if (dir) disk.rmdir(here) else disk.unlink(here)
            }
        }
    }

    private fun mkdir(path: String, mode: Int) {
        val found = find(path, follow = false)
        if (found.node != null) fail(Errno.EEXIST)
        val d = found.dir ?: fail(Errno.ENOENT)
        val perms = mode and NEW_MODE
        val at = far(below(d, found.name))
        busy(d to found.name) {
            quick(d, "mkdir", listOf(at), ask = { s, _ -> s.mkdirLater(at, perms) }) { s, f, again ->
                try {
                    s.check(f)
                } catch (e: SftpError) {
                    if (!again || e.code != SftpError.FAILURE) throw e
                }
            }
            val time = settings.wall() / 1000
            synchronized(lock) {
                val n = take(d, found.name, Attr(4096, Attr.DIR or perms, time, time), null)
                // Nothing can be in it yet.
                n.listedAt = now()
                n.allowedAt = now()
            }
        }
    }

    private fun symlink(path: String, target: String) {
        val found = find(path, follow = false)
        if (found.node != null) fail(Errno.EEXIST)
        val d = found.dir ?: fail(Errno.ENOENT)
        busy(d to found.name) {
            net { s, again ->
                try {
                    s.check(s.symlinkLater(target, far(below(d, found.name))))
                } catch (e: SftpError) {
                    if (!again || e.code != SftpError.FAILURE) throw e
                }
            }
            val time = settings.wall() / 1000
            synchronized(lock) { take(d, found.name, Attr(target.length.toLong(), Attr.LINK or 0x1FF, time, time), target) }
        }
    }

    private fun rename(from: String, to: String, flags: Int) {
        if (flags and RENAME_NOREPLACE.inv() != 0) fail(Errno.EINVAL)
        // Before anything is listed again: what comes with that, no program can have known.
        val seen = synchronized(lock) { to.split('/').fold(root as Node?) { d, name -> if (name.isEmpty()) d else d?.kids?.get(name) } }
            ?.takeIf { it.attr.isFile && !it.touched }?.let { version(it.attr) }
        val n = find(from, follow = false).node ?: fail(Errno.ENOENT)
        val goal = find(to, follow = false)
        val d = goal.dir ?: fail(if (goal.node === root) Errno.EBUSY else Errno.ENOENT)
        val old = goal.node
        if (n === root) fail(Errno.EBUSY)
        if (old === n) return
        if (old != null) {
            if (flags and RENAME_NOREPLACE != 0) fail(Errno.EEXIST)
            if (old.attr.isDir != n.attr.isDir) fail(if (old.attr.isDir) Errno.EISDIR else Errno.ENOTDIR)
            if (old.attr.isDir) {
                list(old)
                if (old.kids.isNotEmpty()) fail(Errno.ENOTEMPTY)
            }
        }
        if (generateSequence(d) { it.parent }.any { it === n }) fail(Errno.EINVAL)
        if (n.attr.isDir) renameFolder(n, d, goal.name, old) else renameFile(n, d, goal.name, old, seen)
    }

    /** Both here and in the nodes. */
    private fun move(n: Node, d: Node, name: String, old: Node?) = synchronized(lock) {
        val from = n.path
        val before = n.parent!!.depth
        val to = below(d, name)
        val at = near(to)
        if (old?.attr?.isDir == true) disk.rmdir(at)
        val r = try {
            journal.moving(from, to) { disk.rename(near(from), at) }
        } catch (e: IOException) {
            log("journal: $e")
            disk.rename(near(from), at)
        }
        if (r < 0) {
            n.parent?.listedAt = NEVER
            d.listedAt = NEVER
            fail(-r)
        }
        if (old != null) {
            // The journal's entry of that name is the other one's by now.
            if (old.touched && !n.touched) journal.remove(to)
            old.touched = false
            forget(old)
        }
        n.parent?.kids?.remove(n.name, n)
        n.name = name
        n.parent = d
        d.kids[name] = n
        if (n.touched) watch(d)
        // Links are written for the depth they are at.
        if (d.depth != before) each(n) {
            if (it.attr.isLink) {
                disk.unlink(near(it))
                placeLink(it)
            }
        }
    }

    private fun moveThere(n: Node, d: Node, name: String) {
        val from = far(n)
        val to = far(below(d, name))
        answered(from, to)
        val aside = "$UPLOAD${settings.device}-${numbers.incrementAndGet()}$OLD"
        uploading += aside
        try {
            net { s, again ->
                try {
                    s.replace(from, to, if (n.attr.isDir) null else "${far(d).trimEnd('/')}/$aside")
                } catch (e: SftpError) {
                    if (!again || e.code != SftpError.NO_SUCH_FILE) throw e
                }
            }
        } finally {
            uploading -= aside
        }
    }

    /**
     * Files that were renamed out of [d] or in it and aren't uploaded yet
     * still have their old names there, which wouldn't be found after it
     * moved, and keep it from being deleted.
     */
    private fun leave(d: Node) {
        val at = far(d) + "/"
        for (n in leftovers.entries.filter { it.key.startsWith(at) }.map { it.value.node }.distinct()) if (!n.gone && dirty(n)) upload(n, force = true)
    }

    private fun renameFolder(n: Node, d: Node, name: String, old: Node?) {
        leave(n)
        movers.incrementAndGet()
        try {
            moves.write {
                busy(n.parent to n.name, d to name) {
                    answered(far(n), far(below(d, name)))
                    // Not every server replaces an empty folder.
                    if (old != null) net { s, _ -> s.take(s.rmdirLater(far(old))) }
                    moveThere(n, d, name)
                    move(n, d, name, old)
                }
            }
        } finally {
            movers.decrementAndGet()
        }
    }

    /** Whether [old] isn't what it was [seen] as any more on the other machine. */
    private fun isChangedThere(old: Node, seen: Version?): Boolean {
        if (!old.attr.isFile) return false
        val there = net { s, _ -> s.lookOf(s.lstatLater(far(old))) }
        return !isExpected(there, if (old.touched) old.base else seen ?: version(old.attr), old.ours)
    }

    private fun renameFile(n: Node, d: Node, name: String, old: Node?, seen: Version?) {
        // The file it replaces may just be on its way: that ends first, and what it
        // left there is what this one replaces.
        if (old != null) {
            old.gone = true
            synchronized(old) {}
        }
        try {
            own(n) {
                busy(n.parent to n.name, d to name) {
                    val from = far(n)
                    val to = far(below(d, name))
                    val waits = n.touched && dirty(n)
                    if (!waits && old != null && isChangedThere(old, seen)) {
                        // Both are kept then, which the upload sees to.
                        fetch(n)
                        if (!has(n)) fail(Errno.EBUSY)
                        n.base = version(n.attr)
                        n.synced = Local(-1, 0, 0)
                        touch(n, Saved.CLOSED)
                    }
                    if (waits || n.touched && dirty(n)) {
                        // Only here: its upload puts it straight to its new name.
                        val left = Left(n, n.base, n.ours)
                        val there = when {
                            old == null -> leftovers[to]
                            old.touched -> Left(old, old.base, old.ours)
                            else -> Left(old, seen ?: version(old.attr), null)
                        }
                        move(n, d, name, old)
                        leftovers[from] = left
                        inherit(old, n, to)
                        n.base = there?.base
                        n.ours = there?.ours
                        n.modeTo = n.modeTo ?: modeOf(n.attr)
                        // Who renames what it wrote is done with it.
                        if (n.saved == Saved.OPEN && !disk.writing(near(n))) n.saved = Saved.CLOSED
                        noted(n)
                        later(n)
                    } else {
                        moveThere(n, d, name)
                        move(n, d, name, old)
                        inherit(old, n, to)
                        if (leftovers.values.any { it.node === n }) ahead.execute { dropLeft(n) }
                    }
                }
            }
        } catch (t: Throwable) {
            if (old != null) {
                old.gone = false
                if (old.touched) later(old)
            }
            throw t
        }
    }

    /** [n] takes the place of [old] at [to] there: what [old] was called before is its to delete now, and [to] nobody's. */
    private fun inherit(old: Node?, n: Node, to: String) {
        leftovers.remove(to)
        if (old != null) leftovers.replaceAll { _, l -> if (l.node === old) Left(n, l.base, l.ours) else l }
    }

    private fun chmod(path: String, mode: Int) {
        val n = find(path, follow = true).node ?: fail(Errno.ENOENT)
        val perms = mode and 0xFFF
        fun here() {
            n.attr = n.attr.copy(mode = n.attr.mode and Attr.FMT or perms)
            disk.chmod(near(n), modeOf(n.attr))
        }
        own(n) {
            if (n.touched && dirty(n)) {
                n.modeTo = perms
                noted(n)
                return here()
            }
        }
        busy(n.parent to n.name) {
            val at = far(n)
            tell(n, "chmod") { it.setstatLater(at, mode = perms) }
            here()
        }
    }

    private fun utimes(path: String, t: LongArray, noFollow: Boolean) {
        val n = find(path, follow = !noFollow).node ?: fail(Errno.ENOENT)
        /** The mark of a hollow file stays, and comes from nowhere else, such as `cp -p`. */
        fun here(): Int {
            val hollow = n.attr.isFile && disk.lstat(near(n))?.hollow == true
            val ns = if (hollow && t[1] != FolderDisk.OMIT_NS) FolderDisk.HOLLOW_NS else if (!hollow && t[1] == FolderDisk.HOLLOW_NS) 0 else t[1]
            return disk.utimens(near(n), if (hollow && t[1] == FolderDisk.NOW_NS) settings.wall() / 1000 else t[0], ns, t[2], t[3])
        }
        // SFTP can't do it for a link.
        if (n.attr.isLink) {
            here()
            return
        }
        own(n) {
            busy(n.parent to n.name) {
                val waits = n.attr.isFile && isOurs(n)
                here().let { if (it < 0) fail(-it) }
                if (waits) {
                    // It may look as it did before the change now.
                    n.synced = Local(-1, 0, 0)
                    noted(n)
                    return later(n)
                }
                val stat = disk.lstat(near(n)) ?: fail(Errno.ENOENT)
                val at = far(n)
                tell(n, "utimes") { it.setstatLater(at, atime = stat.sec, mtime = stat.sec) }
                val had = n.have == version(n.attr)
                n.attr = n.attr.copy(mtime = stat.sec)
                if (had) n.have = version(n.attr)
                if (n.synced != null) n.synced = Local(stat.size, stat.sec, stat.nsec)
                if (n.touched) {
                    n.base = version(n.attr)
                    noted(n)
                }
            }
        }
    }

    private fun truncate(path: String, size: Long) {
        val n = find(path, follow = true).node ?: fail(Errno.ENOENT)
        if (n.attr.isDir) fail(Errno.EISDIR)
        if (size < 0) fail(Errno.EINVAL)
        recheck(n, strict = true)
        own(n) {
            if (size > 0) repeat(OPENS) { if (!has(n) && !isOurs(n)) fetch(n) }
            synchronized(lock) {
                if (stopping) fail(Errno.ENOTCONN)
                if (n.gone) fail(Errno.ENOENT)
                if (size > 0 && !has(n) && !isOurs(n)) fail(Errno.EBUSY)
                if (!n.touched) n.base = version(n.attr)
                if (n.synced == null) n.synced = local(n)
                touch(n)
                disk.utimens(near(n), n.attr.atime, 0, 0, FolderDisk.OMIT_NS)
                disk.truncate(near(n), size).let { if (it < 0) fail(-it) }
            }
        }
        later(n)
    }

    private var space: ByteArray? = null
    private var spaceAt = NEVER

    /** `struct statfs64`. Kept for a while: some programs ask all the time. */
    private fun statfs(): ByteArray {
        synchronized(this) { space?.takeIf { now() - spaceAt < SPACE_MS }?.let { return it } }
        val v = try {
            net { s, _ -> s.statvfs(remoteRoot) }
        } catch (e: Failure) {
            if (e.errno != Errno.EOPNOTSUPP && e.errno != Errno.EIO) throw e
            // It doesn't say: nothing known, as sshfs has it.
            longArrayOf(4096, 4096, 0, 0, 0, 0, 0, 0, 0, 0, 255)
        }
        val (bsize, frsize, blocks) = v
        return ByteBuffer.allocate(120).order(ByteOrder.nativeOrder())
            .putLong(FUSE_MAGIC).putLong(bsize).putLong(blocks).putLong(v[3]).putLong(v[4]).putLong(v[5]).putLong(v[6])
            .putInt(1).putInt(1).putLong(v[10]).putLong(frsize).putLong(0).array()
            .also { synchronized(this) { space = it; spaceAt = now() } }
    }

    // ---- large files: read as programs read them ----

    private fun stream(n: Node): FolderStreams.Passed {
        val r = Reader(n, n.attr)
        r.check()
        val p = streams.open(r)
        r.link = p.link
        open[p.link] = n
        return p
    }

    private inner class Reader(private val n: Node, private val a: Attr) : FolderStream {
        var link = ""
        private var from: Sftp? = null
        private var handle: ByteArray? = null
        private var chunk = 0L
        private val parts = object : LinkedHashMap<Long, CompletableFuture<Sftp.Reply>>(64, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, CompletableFuture<Sftp.Reply>>) = size > 3 * WINDOW
        }
        /** The part that comes next for a program that reads on, and how many after it are asked for. */
        private var next = -1L
        private var window = 1

        override val size: Long get() = a.size

        /** It is there, as it was listed. */
        fun check() = transfer(a.size) { s, _ -> ready(s) }

        private fun ready(s: Sftp): ByteArray {
            handle?.let { if (from === s) return it }
            val at = far(n)
            if (version(s.lstat(at)) != version(a)) fail(Errno.ESTALE)
            val h = s.open(at, Sftp.O_READ)
            handle?.let { old -> from?.closeQuietly(old) }
            handle = h
            from = s
            chunk = s.chunk.toLong()
            parts.clear()
            return h
        }

        override fun read(offset: Long, n: Int, into: ByteArray): Int = synchronized(this) {
            transfer(a.size, READ_WAIT_MS) { s, _ ->
                val h = ready(s)
                val want = minOf(n.toLong(), a.size - offset).toInt()
                if (want <= 0) return@transfer 0
                fun ask(i: Long) = parts.getOrPut(i) { s.readLater(h, i * chunk, minOf(chunk, a.size - i * chunk).toInt()) }
                val first = offset / chunk
                window = if (first == next || first == next - 1) minOf(window * 2, WINDOW) else 1
                val last = (offset + want - 1) / chunk
                next = last + 1
                for (i in first..minOf(last + window, (a.size - 1) / chunk)) ask(i)
                var got = 0
                while (got < want) {
                    val at = offset + got
                    val i = at / chunk
                    val skip = (at - i * chunk).toInt()
                    var b = s.dataOf(ask(i)) ?: fail(Errno.EIO)
                    var start = skip
                    if (skip >= b.size) {
                        // Less than was asked for.
                        b = s.dataOf(s.readLater(h, at, want - got)) ?: fail(Errno.EIO)
                        start = 0
                    }
                    val m = minOf(want - got, b.size - start)
                    if (m <= 0) fail(Errno.EIO)
                    b.copyInto(into, got, start, start + m)
                    got += m
                }
                got
            }
        }

        override fun released() {
            open.remove(link)
            handle?.let { from?.closeQuietly(it) }
        }
    }

    companion object {
        /** What uploads are called until they are complete. Not shown. */
        const val UPLOAD = ".tawc-up-"
        /** After that: what was there, until the new one has its name. */
        private const val OLD = "-old"

        /** What uploads that run are called, of all folders: two may be the same one there. */
        private val uploading = ConcurrentHashMap.newKeySet<String>()

        private const val NEVER = Long.MIN_VALUE / 4
        /** A listing this old isn't looked at twice, and programs needn't ask again for that long. */
        private const val FRESH_MS = 3_000L
        private const val OLD_MS = 20_000L
        private const val ALLOWED_MS = 10_000L
        private const val IN_A_ROW_MS = 5_000L
        private const val CHECKS_IN_A_ROW = 8
        /** From so many folders in a row on a program is taken to go through all of them. */
        private const val WALKS = 3
        /** How many to be ahead of it, below where it is and beside that. */
        private const val BELOW_AHEAD = 256
        private const val FOLDERS_AHEAD = 64
        private const val FILES_AHEAD = 24
        /** Fetched ahead up to this size. */
        private const val SMALL = 128L * 1024
        /** From this size on a transfer gets the other connection. */
        private const val LARGE = 4L shl 20
        /** Reads or writes on their way at once. */
        private const val WINDOW = 32
        private const val SPACE_MS = 10_000L
        private const val KEEP_MS = 60_000L
        private const val UPLOAD_AGAIN_MS = 2_000L
        private const val UPLOAD_REFUSED_MS = 15_000L
        /** After so many it goes on and the program waits. */
        private const val MAX_YIELDS = 5
        private const val UPLOAD_WAIT_MS = 600_000L
        private const val READ_WAIT_MS = 30_000L
        private const val IN_USE_MS = 1_500L
        /** From the answer to a program until it has opened the file. */
        private const val HELD_MS = 1_000L
        private const val SHUT_MS = 2_000L
        /** Longer than the kernel's clock for files takes to go on. */
        private const val TICK_MS = 20L
        /** How often to begin again when a file changes meanwhile. */
        private const val OPENS = 4
        private const val FETCHES = 3
        private const val AWAY_MS = 700L
        private const val IDLE_MS = 5 * 60_000L
        private const val BULK_IDLE_MS = 60_000L
        private const val FOLLOW_MS = 5_000L
        private const val FOLLOW_MAX_MS = 60_000L
        private const val MAX_FOLLOWED = 16

        /** As programs make files, with the usual umask. */
        private const val NEW_MODE = 0x1ED
        private const val FUSE_MAGIC = 0x65735546L

        private const val AT_REMOVEDIR = 0x200
        private const val RENAME_NOREPLACE = 1
        private const val O_ACCMODE = 3
        private const val O_CREAT = 0x40
        private const val O_EXCL = 0x80
        private const val O_TRUNC = 0x200
        private const val O_PATH = 0x200000

        private val CHANGES = setOf(
            FolderOp.UNLINK, FolderOp.MKDIR, FolderOp.RENAME, FolderOp.SYMLINK, FolderOp.CHMOD, FolderOp.UTIMES,
            FolderOp.TRUNCATE, FolderOp.CREATE,
        )
    }
}

internal object Links {
    private const val OUTSIDE = "/.outside-this-folder"

    /** Whether it goes up again after a name. */
    fun isWinding(link: String): Boolean {
        val parts = link.split('/').filter { it.isNotEmpty() && it != "." }
        return ".." in parts.dropWhile { it == ".." }
    }

    /**
     * The link text [link], [depth] folders below [root] on the other
     * machine, as it has to be here: relative and inside, or leading nowhere.
     */
    fun here(root: String, depth: Int, link: String): String {
        val inside = when {
            !link.startsWith("/") -> null
            root == "/" -> link.trimStart('/')
            link == root -> ""
            link.startsWith("$root/") -> link.removePrefix("$root/")
            else -> return OUTSIDE + link
        }
        val out = ArrayList<String>()
        if (inside != null) repeat(depth) { out += ".." }
        for (part in (inside ?: link).split('/')) when {
            part.isEmpty() || part == "." -> {}
            part == ".." && out.isNotEmpty() && out.last() != ".." -> out.removeAt(out.size - 1)
            else -> out += part
        }
        if (out.takeWhile { it == ".." }.size > depth) return "$OUTSIDE/${link.trimStart('/')}"
        return out.joinToString("/").ifEmpty { "." }
    }
}
