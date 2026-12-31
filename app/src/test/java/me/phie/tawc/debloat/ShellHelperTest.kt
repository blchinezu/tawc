package me.phie.tawc.debloat

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** The helper as a process of its own, with a script in place of Android's `cmd`. */
class ShellHelperTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var helper: Process
    private lateinit var calls: File
    private var id = 0

    @Before
    fun start() {
        calls = tmp.newFile("calls")
        val dir = tmp.root.path
        val cmd = File(tmp.newFolder("bin"), "cmd")
        cmd.writeText(
            """
            #!/bin/sh
            echo "${'$'}*" >> $dir/calls
            case "${'$'}1 ${'$'}2" in
            "settings get") cat $dir/check ;;
            "settings put") echo "${'$'}5" > $dir/check ;;
            "settings delete") echo null > $dir/check ;;
            "package install-create") echo "Success: created install session [7]" ;;
            "package install-write")
                [ -e $dir/full ] && { echo "Error: failed to write; no space"; exit 1; }
                cat > "$dir/${'$'}6"; echo "Success: streamed ${'$'}4 bytes" ;;
            "package install-commit")
                cp $dir/check $dir/check-then
                [ -e $dir/refuse ] && { echo "Failure [INSTALL_FAILED_INVALID_APK: no]"; exit 1; }
                echo Success ;;
            esac
            """.trimIndent() + "\n",
        )
        cmd.setExecutable(true)
        check("null")
        helper = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), ShellHelper::class.java.name)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .apply { environment()["PATH"] = cmd.parent + ":" + System.getenv("PATH") }
            .start()
        assertEquals(ShellWire.Reply(0, null), answer())
    }

    @After
    fun stop() {
        helper.destroyForcibly()
    }

    private fun check(value: String) = File(tmp.root, "check").writeText("$value\n")
    private fun check() = File(tmp.root, "check").readText().trim()

    private fun answer() = ShellWire.parse(ShellWire.line(helper.inputStream)!!)

    private fun ask(verb: String, target: String, bytes: ByteArray = ByteArray(0)): ShellWire.Reply {
        helper.outputStream.write((ShellWire.Request(++id, verb, 0, target).line() + "\n").toByteArray() + bytes)
        helper.outputStream.flush()
        return answer()!!.also { assertEquals(id, it.id) }
    }

    private fun end() {
        helper.outputStream.close()
        assertTrue(helper.waitFor(20, TimeUnit.SECONDS))
    }

    @Test
    fun installsInPartsWithTheCheckOff() {
        val base = ByteArray(300_000) { (it * 7).toByte() }
        val split = "\n1\tcommit\t0\t7\n".toByteArray()
        assertEquals("7", ask("create", "${base.size + split.size}").value)
        assertEquals(null, ask("write", "7:${base.size}:base.apk", base).error)
        assertEquals(null, ask("write", "7:${split.size}:1.apk", split).error)
        assertEquals("null", ask("check-off", "x").value)
        assertEquals(null, ask("commit", "7").error)
        assertEquals(null, ask("check-back", "null").error)
        assertArrayEquals(base, File(tmp.root, "base.apk").readBytes())
        assertArrayEquals(split, File(tmp.root, "1.apk").readBytes())
        assertEquals("0", File(tmp.root, "check-then").readText().trim())
        assertEquals("null", check())
        end()
        assertTrue(calls.readLines().none { "abandon" in it })
        assertEquals("package install-create -r -t --user 0 -S ${base.size + split.size}", calls.readLines().first())
    }

    @Test
    fun aPartThatFailsLeavesTheLineClean() {
        File(tmp.root, "full").createNewFile()
        ask("create", "300000")
        assertEquals("Error: failed to write; no space", ask("write", "7:300000:base.apk", ByteArray(300_000)).error)
        assertEquals("0", ask("check-off", "x").let { check() })
        end()
        // What was under way is undone.
        assertTrue("package install-abandon 7" in calls.readLines())
        assertEquals("null", check())
    }

    @Test
    fun androidsReasonComesBack() {
        File(tmp.root, "refuse").createNewFile()
        ask("create", "1")
        ask("write", "7:1:base.apk", ByteArray(1))
        assertEquals("Failure [INSTALL_FAILED_INVALID_APK: no]", ask("commit", "7").error)
    }

    @Test
    fun theCheckStaysAsTheUserHasIt() {
        check("1")
        assertEquals("1", ask("check-off", "x").value)
        end()
        assertEquals("1", check())
        assertTrue("settings put global verifier_verify_adb_installs 1" in calls.readLines())
    }

    @Test
    fun aConnectionThatEndsInTheMiddle() {
        ask("create", "300000")
        helper.outputStream.write((ShellWire.Request(++id, "write", 0, "7:300000:base.apk").line() + "\n").toByteArray() + ByteArray(1000))
        end()
        assertTrue("package install-abandon 7" in calls.readLines())
    }

    @Test
    fun tawcItselfIsOpenedAgain() {
        ask("create", "1")
        ask("write", "7:1:base.apk", ByteArray(1))
        ask("check-off", "x")
        // Android ended TAWC meanwhile: nobody reads the answer.
        helper.outputStream.write((ShellWire.Request(++id, "commit-self", 0, "7:me.phie.tawc").line() + "\n").toByteArray())
        end()
        assertEquals("null", check())
        assertEquals("0", File(tmp.root, "check-then").readText().trim())
        assertTrue(calls.readLines().last().endsWith("-n me.phie.tawc/me.phie.tawc.MainActivity"))
    }

    @Test
    fun extraFilesThatCantBeWritten() {
        // There is no such folder here: the bytes still don't end up as requests.
        assertTrue(ask("obb", "com.game:200000:main.1.com.game.obb", ByteArray(200_000)).error != null)
        assertEquals(null, ask("check-off", "x").error)
    }
}
