package me.phie.tawc.folders

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** The machine was reached, but trying again changes nothing: a wrong password, another key than before. */
class LinkRefused(text: String) : IOException(text)

/**
 * A connection that is made when something needs it, and made again when it
 * is lost. [connect] is one attempt; it runs on a thread of its own, so that
 * whoever needs the line waits only as long as they want to.
 */
internal class FolderLine(
    private val name: String,
    private val now: () -> Long,
    private val log: (String) -> Unit,
    private val connect: () -> Sftp,
) {
    private val lock = Any()
    private var current: Sftp? = null
    private var last: Sftp? = null
    private var attempt: CompletableFuture<Sftp>? = null
    private var had = false
    @Volatile private var refusedAt = NEVER
    /** When to try next. Less and less often while nobody waits for it: each time costs power. */
    @Volatile private var notBefore = NEVER
    private var pause = AGAIN_MS
    /** Completed when [notBefore] is sooner than it was. */
    @Volatile private var sooner = CompletableFuture<Unit>()
    @Volatile private var lastUse = now()
    @Volatile private var stopped = false

    /** Why the last attempt failed; null once one worked. */
    @Volatile var error: Throwable? = null
        private set

    val isUp: Boolean get() = synchronized(lock) { current?.dead == null && current != null }
    val idleFor: Long get() = if (synchronized(lock) { current?.inFlight ?: 0 } > 0) 0 else now() - lastUse

    /**
     * Runs [f] with the connection. Lost meanwhile: again, with a new one,
     * and `again` set, since the other machine may have done it before.
     * Gives up after [waitMs] with ETIMEDOUT.
     */
    fun <T> use(waitMs: Long, f: (Sftp, again: Boolean) -> T): T {
        val until = now() + waitMs
        if (waitMs <= SOON_MS) hurry(AGAIN_MS)
        var again = false
        while (true) {
            val begun = now()
            try {
                val s = get(until)
                lastUse = now()
                return f(s, again).also { lastUse = now() }
            } catch (e: SftpLost) {
                again = true
                if (stopped) fail(Errno.ENOTCONN)
                log("$name: lost: ${e.message}")
                if (now() > until) fail(Errno.ETIMEDOUT)
                // One that is over right away would be made over and over.
                if (now() - begun < AGAIN_MS) Thread.sleep(AGAIN_MS)
            } catch (e: SftpError) {
                fail(errnoOf(e))
            }
        }
    }

    private fun get(until: Long): Sftp {
        while (true) {
            if (stopped) fail(Errno.ENOTCONN)
            val f = synchronized(lock) {
                current?.let { if (it.dead == null) return it }
                // Not over and over: some machines shut out who does that.
                if (now() - refusedAt < REFUSED_MS) fail(Errno.EACCES)
                attempt ?: if (now() >= notBefore) begin() else null
            }
            if (f == null) {
                if (now() > until) fail(Errno.ETIMEDOUT)
                try {
                    sooner.get((minOf(notBefore, until) - now()).coerceIn(1, 1_000), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                }
                continue
            }
            try {
                return f.get(maxOf(1, until - now()), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                fail(Errno.ETIMEDOUT)
            } catch (e: ExecutionException) {
                if (e.cause is LinkRefused) fail(Errno.EACCES)
                if (now() > until) fail(Errno.ETIMEDOUT)
            }
        }
    }

    private fun hurry(ms: Long) = synchronized(lock) {
        pause = AGAIN_MS
        if (notBefore > now() + ms) {
            notBefore = now() + ms
            sooner.also { sooner = CompletableFuture() }.complete(Unit)
        }
    }

    private fun begin() = CompletableFuture<Sftp>().also { f ->
        attempt = f
        val before = last
        thread(name = "folder-$name", isDaemon = true) {
            try {
                // What was sent there and lost has to be known before anything new is sent.
                before?.awaitEnd()
                val s = connect()
                val keep = synchronized(lock) {
                    attempt = null
                    pause = AGAIN_MS
                    last = s
                    if (!stopped) current = s
                    !stopped
                }
                if (!keep) throw SftpLost("stopped").also { s.fail("stopped") }
                lastUse = now()
                if (had) log("$name: connected again")
                had = true
                error = null
                f.complete(s)
            } catch (t: Throwable) {
                log("$name: ${t.message ?: t}")
                error = t
                synchronized(lock) {
                    attempt = null
                    notBefore = now() + pause
                    pause = minOf(pause * 2, PAUSE_MS)
                    if (t is LinkRefused) refusedAt = now()
                }
                f.completeExceptionally(t)
            }
        }
    }

    /** The first connection: one attempt, however long the user takes to answer its questions. Throws what it said. */
    fun connectNow() {
        val f = synchronized(lock) { attempt ?: begin() }
        try {
            f.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /** Makes the connection for later, without waiting for it. */
    fun warmUp() {
        synchronized(lock) {
            if (stopped || current?.dead == null && current != null || attempt != null || now() - refusedAt < REFUSED_MS || now() < notBefore) return
            begin()
        }
    }

    /** It is made again when something needs it. */
    fun drop(why: String) {
        synchronized(lock) { current.also { current = null } }?.fail(why)
    }

    /** The network isn't the one from before: nothing to wait for on the old connection. Also lets a refused login try again. */
    fun networkChanged() {
        refusedAt = NEVER
        drop("the network changed")
        hurry(0)
    }

    fun stop() {
        stopped = true
        drop("stopped")
    }

    companion object {
        private const val AGAIN_MS = 500L
        private const val PAUSE_MS = 60_000L
        /** Who waits no longer than this is a program. */
        private const val SOON_MS = 30_000L
        private const val NEVER = Long.MIN_VALUE / 4
        private const val REFUSED_MS = 60_000L

        fun errnoOf(e: SftpError): Int = when (e.code) {
            SftpError.NO_SUCH_FILE -> Errno.ENOENT
            SftpError.PERMISSION_DENIED -> Errno.EACCES
            SftpError.UNSUPPORTED -> Errno.EOPNOTSUPP
            else -> Errno.EIO
        }
    }
}
