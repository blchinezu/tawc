package me.phie.tawc.keepass

import me.phie.tawc.compositor.OpenWindow
import me.phie.tawc.launcher.DesktopEntryFile
import me.phie.tawc.launcher.EntryLauncher
import java.io.File

/**
 * What TAWC knows about KeePassXC, 2.7 and 2.8 (notes/keepassxc.md): how to
 * tell its program and windows, whether one shows a locked database, and
 * which databases it remembers. Pure but for [databases].
 */
internal object KeePassXc {
    /** On the session bus, for other programs: `openDatabase(file, password, key file)`. */
    const val BUS_NAME = "org.keepassxc.KeePassXC.MainWindow"
    const val BUS_PATH = "/keepassxc"

    private const val APP_ID = "org.keepassxc.KeePassXC"
    const val PROGRAM = "keepassxc"
    private const val TITLE = "KeePassXC"

    /** Whether the command [exec] starts it. */
    fun runs(exec: String): Boolean =
        EntryLauncher.execArgv0(DesktopEntryFile.splitExec(exec).command)?.substringAfterLast('/') == PROGRAM

    /** Whether [name], from `/proc/<pid>/comm`, is its. */
    fun isProgram(name: String): Boolean = name == PROGRAM

    fun isWindow(w: OpenWindow): Boolean =
        w.appId.equals(APP_ID, ignoreCase = true) || w.appId.equals(PROGRAM, ignoreCase = true) || w.desktopId == APP_ID

    enum class Shows {
        /** A locked database: its page asks for the password. */
        LOCKED,
        /** No database at all, or none yet. */
        NOTHING,
        /** An open one, or another page or dialog. */
        OTHER,
    }

    /** What the main window's [title] says, like `home.kdbx [Locked] - KeePassXC`. */
    fun shows(title: String): Shows = when {
        title == TITLE -> Shows.NOTHING
        lockedName(title) != null -> Shows.LOCKED
        else -> Shows.OTHER
    }

    /** The name of the locked database in [title], mostly its file's; null if it shows no locked one. */
    fun lockedName(title: String): String? =
        LOCKED.matchEntire(title)?.takeIf { it.groupValues[2] in WORDS }?.groupValues?.get(1)

    /** A database it had open, with the key file used for it, or "". */
    data class Known(val file: String, val keyFile: String) {
        val name: String get() = file.substringAfterLast('/')
    }

    /** The databases KeePassXC remembers in [rootfs], the last one first. Reads files. */
    fun databases(rootfs: File): List<Known> = STATES
        .map { File(rootfs, "$HOME/$it") }.filter { it.isFile }.sortedByDescending { it.lastModified() }
        .flatMap { f -> runCatching { databases(f.readText()) }.getOrDefault(emptyList()) }
        .distinctBy { it.file }

    /** From its settings file for this computer. */
    internal fun databases(text: String): List<Known> {
        fun list(key: String) = QtIni.raw(text, key)?.let(QtIni::strings).orEmpty()
        val keys = QtIni.raw(text, "LastKeyFiles")?.let(QtIni::stringMap).orEmpty()
        return (list("LastDatabases") + list("LastOpenedDatabases")).filter { it.startsWith("/") }.distinct()
            .map { Known(it, keys[it].orEmpty()) }
    }

    private const val HOME = "root"
    /** 2.8, then 2.7. */
    private val STATES = listOf(".local/state/keepassxc/keepassxc.ini", ".cache/keepassxc/keepassxc.ini")

    /** `*` for unsaved changes. */
    private val LOCKED = Regex("(.*?) *\\[([^\\[\\]]+)]\\*? - $TITLE")

    /** "%1 [Locked]" in the translations of 2.7 and 2.8. */
    internal val WORDS = (
        "Locked|잠김|blocat|bloccato|Bloqueada|Bloqueado|bloquejat|Đã khóa|Dikunci|E kyçur|Gesperrt|Ittwasekkeṛ|Kilitli|Låst|Lukittu|lukus|" +
            "Naka-lock|uzamčeno|Užrakinta|vergrendeld|verrouillé|verrouillée|Zablokowana|Zaklenjeno|Zaključano|Zamknutá|Zárolva|Κλειδωμένη|" +
            "Блокирано|Заблакавана|заблокировано|Заблоковано|Заключен|נעול|ถูกล็อก|လော့ချထားသည်|បានចាក់សោ|ロック|已鎖定|锁定"
        ).split('|').toSet()
}
