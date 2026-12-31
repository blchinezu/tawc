package me.phie.tawc.launcher

import me.phie.tawc.terminal.SshTile
import me.phie.tawc.terminal.TerminalChoices

/**
 * Changes of one tile, from the store's record of it to the new one. A
 * program of the distro ([LauncherEntry.Source.DESKTOP]) and TAWC's own tiles
 * keep only what differs from what they came with; a website, an SSH
 * connection or an own command keeps all of it. Pure.
 */
internal object TileEdit {
    private fun LauncherEntry.isOwn() = source == LauncherEntry.Source.SHORTCUT

    /** [typed] as an override of [packaged]: none when it is blank or the same. */
    private fun differs(typed: String, packaged: String): String? = typed.trim().takeIf { it.isNotEmpty() && it != packaged }

    /** What it is called when nobody gave it a name; null: as its command. */
    fun usualName(f: EntryFields): String? = f.web?.url?.takeIf { it.isNotEmpty() }?.let(WebApp::nameFor) ?: f.ssh?.defaultName

    fun name(e: LauncherEntry, f: EntryFields, typed: String): EntryFields =
        f.copy(name = if (e.isOwn()) typed.trim().ifEmpty { usualName(f) } else differs(typed, e.packagedValue("name")))

    fun command(e: LauncherEntry, f: EntryFields, typed: String): EntryFields =
        f.copy(exec = if (e.isOwn()) typed.trim() else differs(typed, e.packagedValue("exec")))

    fun terminal(e: LauncherEntry, f: EntryFields, on: Boolean): EntryFields =
        f.copy(terminal = if (e.isOwn()) on else on.takeIf { it != e.packagedTerminal })

    /** [name]: of the distro's icons; blank: the one it came with. */
    fun icon(e: LauncherEntry, f: EntryFields, name: String): EntryFields = f.copy(
        icon = if (e.isOwn()) name.trim().ifEmpty { null } else differs(name, e.packagedValue("icon")),
        iconFile = null,
        web = f.web?.copy(siteIcon = false),
    )

    /** An image in the store. [fromSite]: the website's own. */
    fun image(f: EntryFields, file: String, fromSite: Boolean): EntryFields =
        f.copy(icon = null, iconFile = file, web = f.web?.copy(siteIcon = fromSite))

    /** [plain] starts it in a TAWC from before websites. */
    fun web(e: LauncherEntry, f: EntryFields, web: WebApp, plain: String): EntryFields {
        // Syncthing's: TAWC knows its address and its command.
        if (!e.isOwn()) return f.copy(web = web.takeIf { it != WebApp.OWN })
        val named = f.name != null && f.name != usualName(f)
        val next = f.copy(web = web, exec = plain)
        return if (named) next else next.copy(name = usualName(next))
    }

    fun ssh(f: EntryFields, ssh: SshTile): EntryFields {
        val named = f.name != null && f.name != usualName(f)
        val next = f.copy(ssh = ssh, exec = ssh.plainCommand(), terminal = true)
        return if (named) next else next.copy(name = usualName(next))
    }

    fun term(f: EntryFields, change: (TerminalChoices) -> TerminalChoices): EntryFields =
        f.copy(term = change(f.term ?: TerminalChoices()).takeUnless { it.isEmpty })

    fun lock(f: EntryFields, on: Boolean, again: Boolean): EntryFields =
        f.copy(locked = on.takeIf { it }, lockAgain = (on && again).takeIf { it })

    fun env(f: EntryFields, rows: List<Pair<String, String>>): EntryFields = f.copy(env = rows.toMap().takeIf { it.isNotEmpty() })

    /** Rows as typed: names trimmed, empty ones gone. */
    fun envRows(typed: List<Pair<String, String>>): List<Pair<String, String>> =
        typed.map { (k, v) -> k.trim() to v }.filter { (k, v) -> k.isNotEmpty() || v.isNotEmpty() }

    /** Names a shell doesn't take, or that are there twice. */
    fun badEnvNames(rows: List<Pair<String, String>>): Set<String> {
        val counts = rows.groupingBy { it.first }.eachCount()
        return counts.keys.filterTo(HashSet()) { !DesktopEntryFile.isValidEnvName(it) || counts.getValue(it) > 1 }
    }
}
