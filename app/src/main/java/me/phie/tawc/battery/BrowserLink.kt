package me.phie.tawc.battery

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.os.SystemClock
import android.util.Log
import me.phie.tawc.AppPaths
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Where Firefox and Zen tell which process shows which window
 * (`install/FirefoxDefaults.kt`, `PAGES`): `share/browser.sock`, in every
 * distro at `/usr/share/tawc/browser.sock`. One connection per running
 * browser, a line of JSON for each change ([BrowserReport]). TAWC says
 * `look` for a report right now, `close <window>` to close one without a
 * question (0: the normal window that was asked to close last), and
 * `reload <window>` to load its page again, without a question either. That
 * ends the page there is, so it may stand still until the browser says
 * `{"reloaded":<window>}`.
 */
internal object BrowserLink {
    private const val TAG = "tawc"
    /** Thousands of open tabs are far below it. */
    private const val MAX_LINE = 4 * 1024 * 1024

    class Browser(val pid: Int, private val socket: LocalSocket) {
        @Volatile var report: BrowserReport? = null
            internal set
        /** Elapsed real time of [report]'s arrival. */
        @Volatile var heardAt = 0L
            internal set
        /** It is ending and waits for all its pages. */
        @Volatile var ending = false
            internal set

        fun look() = say("look")
        fun close(window: Int) = say("close $window")
        fun reload(window: Int) = say("reload $window")

        private fun say(line: String) {
            // A few bytes: they fit even while the browser doesn't read.
            runCatching { socket.outputStream.write("$line\n".toByteArray()) }
        }
    }

    private val browsers = ConcurrentHashMap<Int, Browser>()
    private var started = false

    /** The browser with the main process [pid], if it talks to TAWC. */
    fun of(pid: Int): Browser? = browsers[pid]

    /** Blocking; at app start, before a guest can run. */
    @Synchronized
    fun start(context: Context) {
        if (started) return
        val file = AppPaths.from(context).browserSocket
        try {
            file.parentFile?.mkdirs()
            file.delete()
            val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
            sock.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
            val srv = LocalServerSocket(sock.fileDescriptor)
            started = true
            // [sock] owns the fd that [srv] uses, and closes it when nothing
            // holds it anymore. A field nobody reads wouldn't: R8 drops those.
            thread(name = "tawc-browser-accept", isDaemon = true) { sock.use { accept(srv) } }
        } catch (e: IOException) {
            Log.w(TAG, "battery: browsers can't connect", e)
        }
    }

    private fun accept(srv: LocalServerSocket) {
        while (true) {
            val conn = try {
                srv.accept()
            } catch (e: IOException) {
                Log.w(TAG, "battery: no more browsers can connect", e)
                return
            }
            val peer = runCatching { conn.peerCredentials }.getOrNull()
            if (peer == null || peer.uid != Process.myUid() || peer.pid <= 0) {
                runCatching { conn.close() }
                continue
            }
            thread(name = "tawc-browser", isDaemon = true) { serve(Browser(peer.pid, conn), conn) }
        }
    }

    private fun serve(browser: Browser, conn: LocalSocket) {
        browsers[browser.pid] = browser
        try {
            val reader = conn.inputStream.bufferedReader()
            val line = StringBuilder()
            val buffer = CharArray(8192)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                for (i in 0 until n) {
                    if (buffer[i] != '\n') {
                        line.append(buffer[i])
                        continue
                    }
                    heard(browser, line.toString())
                    line.setLength(0)
                }
                if (line.length > MAX_LINE) break
            }
        } catch (_: IOException) {
        } finally {
            browsers.remove(browser.pid, browser)
            runCatching { conn.close() }
            AppPower.browserChanged(browser.pid)
        }
    }

    private fun heard(browser: Browser, line: String) {
        BrowserReport.reloaded(line)?.let { return AppPower.pageReplaced(browser.pid, it) }
        if (line == """{"bye":true}""") {
            browser.ending = true
        } else {
            browser.report = BrowserReport.parse(line) ?: return
            browser.heardAt = SystemClock.elapsedRealtime()
        }
        AppPower.browserChanged(browser.pid)
    }
}
