package me.phie.tawc.keepass

import android.content.Context
import android.util.Log
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.MethodRunHelper
import me.phie.tawc.install.Sh
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Asks KeePassXC's command line tool whether a password opens a database. It comes with KeePassXC, and changes nothing. */
internal object KeePassCheck {
    enum class Fit {
        FITS, REFUSED, NO_FILE, NO_KEY_FILE,
        /** The files are there, but the password has line breaks: the tool reads one line, KeePassXC itself takes them. */
        LINES,
        UNKNOWN,
    }

    private const val TIMEOUT_S = 90L
    private const val EXIT_NO_FILE = 3
    private const val EXIT_NO_KEY_FILE = 4
    private const val EXIT_NO_TOOL = 5
    private const val EXIT_LINES = 6

    /** Blocking. */
    fun check(context: Context, installId: String, login: DatabaseLogin): Fit = runCatching {
        val store = InstallationStore(context)
        val method = store.load(installId)?.let { InstallationMethod.forKey(context, it.method) } ?: return Fit.UNKNOWN
        val proc = method.startInside(store.rootfsDir(installId).absolutePath, command(login))
        thread(name = "tawc-keepassxc-check", isDaemon = true) {
            if (!proc.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
        // Never an argument, which any program could read. The tool may be gone before it reads it.
        runCatching { proc.outputStream.use { it.write((login.password + "\n").toByteArray()) } }
        of(MethodRunHelper.collectProcess(proc, onLine = null, keepOutput = false).exitCode)
    }.onFailure { Log.w("tawc", "keepassxc: check failed: ${it.javaClass.simpleName}") }.getOrDefault(Fit.UNKNOWN)

    /**
     * A password as it was typed or pasted: one that doesn't fit because of
     * line breaks copied along at its end goes without them. [check] says
     * what fits; the result is what to save, and what came of it.
     */
    internal fun typed(login: DatabaseLogin, check: (DatabaseLogin) -> Fit): Pair<DatabaseLogin, Fit> {
        val cut = DatabaseLogin(login.file, login.keyFile, login.password.trimEnd(*BREAKS))
        if (cut.password.isNotEmpty() && cut.password != login.password && check(cut) == Fit.FITS) return cut to Fit.FITS
        return login to check(login)
    }

    private val BREAKS = charArrayOf('\n', '\r')

    internal fun command(login: DatabaseLogin): String {
        val file = Sh.quote(login.file)
        val key = login.keyFile.ifEmpty { null }?.let(Sh::quote)
        val files = "[ -r $file ] || exit $EXIT_NO_FILE; " + (key?.let { "[ -r $it ] || exit $EXIT_NO_KEY_FILE; " } ?: "")
        if (login.password.any { it in BREAKS }) return files + "exit $EXIT_LINES"
        return "export LC_ALL=C.UTF-8; command -v keepassxc-cli >/dev/null || exit $EXIT_NO_TOOL; " + files +
            "exec keepassxc-cli ls -q" + (key?.let { " -k $it" } ?: "") + (if (login.password.isEmpty()) " --no-password" else "") + " $file"
    }

    internal fun of(exit: Int): Fit = when (exit) {
        0 -> Fit.FITS
        1 -> Fit.REFUSED
        EXIT_NO_FILE -> Fit.NO_FILE
        EXIT_NO_KEY_FILE -> Fit.NO_KEY_FILE
        EXIT_LINES -> Fit.LINES
        else -> Fit.UNKNOWN
    }
}
