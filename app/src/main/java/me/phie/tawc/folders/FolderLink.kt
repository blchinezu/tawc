package me.phie.tawc.folders

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.RootShell
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.WebApps
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.terminal.SshSlot
import me.phie.tawc.terminal.SshTile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What only the user can answer on the way to a machine. */
internal sealed interface FolderQuestion {
    /** Whether the machine's key is the right one; the answer is "yes". */
    class Key(val text: String) : FolderQuestion
    /** A password or the like. [wrong]: the last one wasn't right. */
    class Secret(val text: String, val wrong: Boolean) : FolderQuestion
    /** Whether [files] that wait and were meant for [before] may go to [now]; the answer is "yes". */
    class Elsewhere(val files: Int, val before: String, val now: String) : FolderQuestion
}

/**
 * Connects to the machine of an SSH tile: runs ssh in the distro as the tile
 * would, by the way that fits the network, and answers what it asks
 * (notes/remote-folders.md "The connection"). The tile is as it was when
 * the folder was mounted: what waits for one machine must not go to another.
 */
internal class FolderLink(
    private val context: Context,
    private val installId: String,
    private val tileId: String,
    /** What the user calls it, for a question. */
    private val folder: String,
) {
    private val own = "$installId/$tileId "
    private val tile: SshTile? = LauncherStore(context).load(installId)?.fields(tileId)?.ssh
    private val secrets = LauncherStore(context).passwords(installId).get(tileId)
    private val running = ConcurrentHashMap.newKeySet<Process>()
    /** There was something to ask, with TAWC not on the screen. */
    @Volatile private var unasked = false
    /** Which way the last connection went, and what the tile said. */
    @Volatile private var way: Any? = null

    /** Whether a connection made now would go another way. */
    fun hasMoved(): Boolean = way != null && way != current()

    /** Ends what is being connected, with its question. */
    fun stop() {
        for (p in running) p.end()
    }

    /** Nothing uses this machine any more. */
    fun forget() {
        typed.keys.removeAll { it.startsWith(own) }
    }

    /** Whether it is worth another try now that TAWC is on the screen. Once. */
    fun askAgain(): Boolean = unasked.also { unasked = false }

    /** Null if the user doesn't answer. Two lines that need the same answer ask once. */
    private fun ask(key: String, question: FolderQuestion, ticket: FolderAsk.Ticket): String? = synchronized(typed) {
        typed[key]?.let { return it }
        if (ticket.isOver) return null
        if (!DistroLock.foregroundTracker.isInFront) {
            unasked = true
            return null
        }
        FolderAsk.ask(context, folder, question, ticket)?.also { typed[key] = it }
    }

    /** The machine and [path] on it: for the user, and in a second line exactly. */
    fun target(path: String): String {
        val command = tile?.direct?.command?.trim().orEmpty()
        return "${SshWords.parse(command)?.login ?: command}:${path.ifEmpty { "~" }}\n$command ${tile?.direct?.entry?.trim().orEmpty()}"
    }

    /** [FolderTree.Settings.elsewhere]. */
    fun elsewhere(files: Int, before: String, now: String): Boolean {
        if (!DistroLock.foregroundTracker.isInFront) return false
        val (a, b) = before.lines() to now.lines()
        val line = if (a.first() == b.first()) 1 else 0
        val question = FolderQuestion.Elsewhere(files, a.getOrElse(line) { before }, b.getOrElse(line) { now })
        return FolderAsk.ask(context, folder, question, FolderAsk.Ticket()) != null
    }

    private fun current(): Any? = tile?.let { it.route(it.vpn != null && WebApps.onVpn(context, installId)) }

    /** Blocking. Throws [LinkRefused] when trying again is no use, else IOException. */
    fun connect(): Sftp {
        val launcher = LauncherStore(context)
        val tile = tile ?: throw LinkRefused(context.getString(R.string.folders_no_tile))
        val rootfs = launcher.rootfs(installId)
        if (RootShell.resolveInRootfs(rootfs, "/usr/bin/ssh")?.isFile != true) throw LinkRefused(context.getString(R.string.folders_no_ssh))
        val vpn = tile.vpn != null && WebApps.onVpn(context, installId)
        val route = tile.route(vpn)
        way = route
        val config = RootShell.resolveInRootfs(rootfs, "/root/.ssh/config")?.takeIf { it.isFile && it.length() < MAX_CONFIG }
            ?.let { runCatching { it.readText() }.getOrNull() }
        val name = ".tawc-ask-${nextName()}"
        val dir = File(rootfs, "tmp/$name")
        val command = FolderCommand.of(route, "/tmp/$name", keepAlive = !SshTile.setsKeepAlive(route.command, listOfNotNull(config)))
            ?: throw LinkRefused(context.getString(R.string.folders_command, route.entry?.takeIf { SshWords.parse(it) == null } ?: route.command))
        val hosts = SshSlot.entries.associateWith { slot ->
            (if (slot == SshSlot.ENTRY) route.entry else route.command)?.let { SshWords.parse(it)?.host }
        }

        /** What was answered, "" for the tile's own password. */
        val asked = HashMap<String, String>()
        fun answer(slot: SshSlot, text: String, ticket: FolderAsk.Ticket): String? {
            val key = "$own$slot $text"
            if (FolderCommand.isAboutKey(text)) return ask(key, FolderQuestion.Key(text), ticket)
            // Asked again, the last answer was wrong.
            val again = asked.put(key, "")
            if (again != null) typed.remove(key, again)
            typed[key]?.let { return it.also { asked[key] = it } }
            if (again == null && FolderCommand.isForPassword(text, hosts[slot])) secrets.get(vpn, slot, route)?.let { return it }
            return ask(key, FolderQuestion.Secret(text.trim(), again != null), ticket)?.also { asked[key] = it }
        }

        try {
            prepare(dir)
            return Process(dir, command, ::answer).connect()
        } catch (t: Throwable) {
            clear(dir)
            throw t
        }
    }

    private fun prepare(dir: File) {
        dir.mkdirs()
        Os.chmod(dir.path, 448 /* 0700 */)
        File(dir, FolderCommand.PROGRAM).apply {
            writeText(FolderCommand.ASKPASS)
            setExecutable(true)
        }
        for (p in listOf(FolderCommand.QUESTIONS, FolderCommand.ANSWERS)) Os.mkfifo(File(dir, p).path, 384 /* 0600 */)
    }

    private fun clear(dir: File) {
        for (f in dir.listFiles().orEmpty()) f.delete()
        dir.delete()
    }

    /** One ssh, and the one it reaches the entry machine with. */
    private inner class Process(private val dir: File, private val command: String, private val answer: (SshSlot, String, FolderAsk.Ticket) -> String?) {
        private val errors = StringBuilder()
        @Volatile private var deadline = 0L
        /** The user is being asked: that takes as long as it takes. */
        @Volatile private var asking = false
        @Volatile private var connected = false
        @Volatile private var ended = false
        /** Ended from here. */
        @Volatile private var unwanted = false
        @Volatile private var declined = false
        private val ticket = FolderAsk.Ticket()
        private var proc: java.lang.Process? = null
        private var pid = 0

        fun end() {
            unwanted = true
            ticket.end()
            // With it the one to the entry machine: startInside made it a session of its own.
            if (!ended) runCatching { if (pid > 0) Os.kill(-pid, OsConstants.SIGTERM) else proc?.destroy() }
        }

        fun connect(): Sftp {
            val rootfs = InstallationStore(context).rootfsDir(installId).absolutePath
            val started = CompletableFuture<java.lang.Process>()
            // tawcroot dies with the thread that started it, so that one waits for it too.
            thread(name = "folder-ssh", isDaemon = true) {
                val proc = try {
                    // Uploads go on while the distro is being closed.
                    DistroBusy.bypassing { TawcrootMethod(context).startInside(rootfs, command, null, direct = false, folders = false) }
                } catch (t: Throwable) {
                    started.completeExceptionally(t)
                    return@thread
                }
                val pid = MethodRunHelper.pidOf(proc)
                GuestServices.add(pid)
                started.complete(proc)
                val rc = runCatching { proc.waitFor() }.getOrNull()
                ended = true
                running -= this
                ticket.end()
                GuestServices.remove(pid)
                // Wakes the one that reads the questions.
                runCatching { RandomAccessFile(File(dir, FolderCommand.QUESTIONS), "rw").use { it.write(0) } }
                clear(dir)
                if (connected && !unwanted) Log.i(TAG, "folders: ssh ended with $rc")
            }
            val proc = try {
                started.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
            this.proc = proc
            pid = MethodRunHelper.pidOf(proc)
            deadline = SystemClock.elapsedRealtime() + LIMIT_MS
            running += this
            if (ended) running -= this
            val reader = thread(name = "folder-ssh-err", isDaemon = true) {
                runCatching {
                    proc.errorStream.bufferedReader().forEachLine { synchronized(errors) { if (errors.length < 8192) errors.appendLine(it) } }
                }
            }
            thread(name = "folder-ssh-ask", isDaemon = true) { runCatching { questions() }.onFailure { Log.w(TAG, "folders: questions: $it") } }
            thread(name = "folder-ssh-limit", isDaemon = true) {
                while (!connected && !ended) {
                    if (!asking && SystemClock.elapsedRealtime() > deadline) end()
                    Thread.sleep(250)
                }
            }
            try {
                skipToMark(proc.inputStream)
                return Sftp(proc.inputStream, proc.outputStream, ANSWER_MS, SystemClock::elapsedRealtime, ::end).also { connected = true }
            } catch (e: IOException) {
                end()
                if (declined) throw LinkRefused(context.getString(R.string.folders_declined))
                reader.join(1_000)
                val t = FolderCommand.trouble(synchronized(errors) { errors.toString() })
                val text = t.text.ifEmpty { context.getString(R.string.folders_no_answer) }
                throw if (t.refused) LinkRefused(text) else IOException(text)
            }
        }

        private fun skipToMark(input: InputStream) {
            val line = StringBuilder()
            var read = 0
            while (true) {
                val b = input.read()
                if (b < 0 || ++read > MAX_TALK) throw IOException("no ssh")
                if (b != '\n'.code) line.append(b.toChar()) else if (line.trimEnd().endsWith(FolderCommand.MARK)) return else line.clear()
            }
        }

        private fun questions() {
            // Open for both, so that neither end has to wait for the other to open it.
            RandomAccessFile(File(dir, FolderCommand.QUESTIONS), "rw").use { q ->
                RandomAccessFile(File(dir, FolderCommand.ANSWERS), "rw").use { a ->
                    while (!ended) {
                        val text = java.io.ByteArrayOutputStream()
                        while (true) {
                            val b = q.read()
                            if (b <= 0) break
                            text.write(b)
                        }
                        if (ended || text.size() == 0) return
                        val (who, what) = text.toString("UTF-8").split('\n', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                        val slot = SshSlot.entries.firstOrNull { it.key == who } ?: SshSlot.MACHINE
                        asking = true
                        val said = try {
                            answer(slot, what, ticket)
                        } finally {
                            deadline = SystemClock.elapsedRealtime() + LIMIT_MS
                            asking = false
                        }
                        if (said == null) {
                            // To ssh that would be an empty password, and it would ask twice more.
                            declined = true
                            return end()
                        }
                        a.write("=$said\n".toByteArray())
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "tawc"
        const val MAX_CONFIG = 1L shl 20
        const val MAX_TALK = 64 * 1024
        /** For the connection, without the time the user takes. */
        const val LIMIT_MS = 20_000L
        /** No answer for this long, and nothing else either: it is dead. */
        const val ANSWER_MS = 12_000L

        /** What the user typed, by question, for the next time. Never written anywhere. */
        val typed = ConcurrentHashMap<String, String>()

        val numbers = AtomicInteger()
        fun nextName() = "${android.os.Process.myPid()}-${numbers.incrementAndGet()}"
    }
}
