package me.phie.tawc.folders

import me.phie.tawc.terminal.SshRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class FolderCommandTest {
    private fun words(c: String) = SshWords.parse(c)?.let { listOf(it.start, it.rest, it.host) }

    @Test fun partsOfACommand() {
        assertEquals(listOf("ssh", "me@box", "box"), words("ssh me@box"))
        assertEquals(listOf("ssh", "-p 2222 me@box", "box"), words(" ssh  -p 2222 me@box  tmux attach"))
        assertEquals(listOf("ssh", "me@box -p 22", "box"), words("ssh me@box -p 22 htop -d 5"))
        assertEquals(listOf("ssh", "-i \"/root/my key\" -tt me@box", "box"), words("ssh -i \"/root/my key\" -tt me@box 'a b'"))
        assertEquals(listOf("LANG=C /usr/bin/ssh", "-o 'ProxyCommand nc %h %p' box", "box"), words("LANG=C /usr/bin/ssh -o 'ProxyCommand nc %h %p' box"))
        assertEquals(listOf("ssh", "ssh://me@box", "box"), words("ssh ssh://me@box"))
        assertNull(words("box"))
        assertNull(words("ssh"))
        assertNull(words("ssh -p 22"))
        assertNull(words("mosh me@box"))
    }

    /** Runs the command in a shell with an `ssh` that only tells how it was called, and runs its ProxyCommand as ssh does. */
    private fun calls(route: SshRoute): List<String> {
        val dir = kotlin.io.path.createTempDirectory("ask").toFile()
        try {
            File(dir, "ssh").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |p=
                    |{ printf '%s:' "${'$'}TAWC_ASK_FOR"; for a; do printf ' <%s>' "${'$'}a"; case ${'$'}a in ProxyCommand=*) p=${'$'}{a#ProxyCommand=};; esac; done; echo; } >> $dir/log
                    |[ -z "${'$'}p" ] || /bin/sh -c "exec ${'$'}(printf %s "${'$'}p" | sed 's/%h/box/;s/%p/22/;s/%%/%/g')"
                    |exit 0
                    |""".trimMargin(),
                )
                setExecutable(true)
            }
            val p = ProcessBuilder("/bin/sh", "-c", FolderCommand.of(route, "$dir", keepAlive = false)!!)
                .apply { environment()["PATH"] = "$dir:" + System.getenv("PATH") }.redirectErrorStream(true).start()
            assertEquals(FolderCommand.MARK, p.inputStream.bufferedReader().readText().trim())
            p.waitFor(5, TimeUnit.SECONDS)
            return File(dir, "log").readLines()
        } finally {
            dir.listFiles()!!.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun directly() {
        val (call) = calls(SshRoute("ssh -p 2222 me@box tmux"))
        assertTrue(call, call.startsWith("machine: <-T> <-s> <-o>"))
        assertTrue(call, call.endsWith(" <-p> <2222> <me@box> <sftp>"))
    }

    @Test fun throughAnEntryMachine() {
        val (call, entry) = calls(SshRoute("ssh me@box", "ssh -i '/root/a %b' -p 2200 jump@entry"))
        assertTrue(call, call.endsWith(" <me@box> <sftp>"))
        assertTrue(entry, entry.startsWith("entry: <-o>"))
        assertTrue(entry, entry.endsWith(" <-W> <[box]:22> <-i> </root/a %b> <-p> <2200> <jump@entry>"))
    }

    @Test fun whatTawcCantRebuild() {
        assertNull(FolderCommand.of(SshRoute("box"), "/x", true))
        assertNull(FolderCommand.of(SshRoute("ssh box", "enter"), "/x", true))
    }

    @Test fun whosePassword() {
        assertTrue(FolderCommand.isForPassword("me@box's password: ", "box"))
        assertTrue(FolderCommand.isForPassword("(me@box) Password: ", "box"))
        assertTrue(FolderCommand.isForPassword("Password:", "box"))
        assertFalse(FolderCommand.isForPassword("me@other's password: ", "box"))
        assertFalse(FolderCommand.isForPassword("Enter passphrase for key '/root/.ssh/id_ed25519': ", "box"))
        assertFalse(FolderCommand.isForPassword("Verification code: ", "box"))
        assertTrue(FolderCommand.isAboutKey("Are you sure you want to continue connecting (yes/no/[fingerprint])? "))
    }

    @Test fun whatWentWrong() {
        fun t(s: String) = FolderCommand.trouble(s).let { it.refused to it.text }
        assertEquals(true to "me@box: Permission denied (publickey,password).", t("Permission denied, please try again.\nme@box: Permission denied (publickey,password).\n"))
        assertEquals(
            false to "ssh: Could not resolve hostname entry: Name or service not known",
            t("ssh: Could not resolve hostname entry: Name or service not known\r\nConnection closed by UNKNOWN port 65535\r\n"),
        )
        assertEquals(false to "ssh: connect to host box port 22: Connection refused", t("ssh: connect to host box port 22: Connection refused\n"))
        assertEquals(true to "Offending ED25519 key in /root/.ssh/known_hosts:3", t("@@@@@@@@\n@ WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED! @\nOffending ED25519 key in /root/.ssh/known_hosts:3\nHost key verification failed.\n"))
        assertEquals(
            true to "channel 0: open failed: administratively prohibited: open failed",
            t("channel 0: open failed: administratively prohibited: open failed\r\nstdio forwarding failed\r\nConnection closed by UNKNOWN port 65535\r\n"),
        )
        assertEquals(false to "", t(""))
    }

    @Test fun foldersAreShownByName() {
        fun f(at: String) = RemoteFolder(at.hashCode().toString(36).trimStart('-'), "box", "", at)
        val all = listOf(f("/root/work"), f("/srv/Media"), f("/root/Zeta"), f("/root/Media"), f("/root/archive"))
        assertEquals(listOf("/root/archive", "/root/Media", "/srv/Media", "/root/work", "/root/Zeta"), all.sortedWith(RemoteFolder.BY_NAME).map { it.at })
    }
}
