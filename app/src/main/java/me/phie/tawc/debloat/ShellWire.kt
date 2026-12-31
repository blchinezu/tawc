package me.phie.tawc.debloat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * The lines between TAWC and [ShellHelper]: `id verb user target` one
 * way, `TAWC id ok`, `TAWC id ok value` or `TAWC id fail reason` back,
 * tab-separated. The mark tells answers from whatever adb prints. The
 * bytes of a file follow the line that announces them ([pass]).
 */
internal object ShellWire {
    private const val MARK = "TAWC"
    /** A package, a number, a key's fingerprint, or several of them with colons between. */
    private val TARGET = Regex("[A-Za-z0-9_.:]+")

    data class Request(val id: Int, val verb: String, val user: Int, val target: String) {
        fun line(): String = "$id\t$verb\t$user\t$target"
    }

    /** [error] null: it worked, maybe with a [value]. */
    data class Reply(val id: Int, val error: String?, val value: String = "")

    fun request(line: String): Request? {
        val f = line.trimEnd('\r').split('\t')
        if (f.size != 4 || !f[3].matches(TARGET)) return null
        return Request(f[0].toIntOrNull() ?: return null, f[1], f[2].toIntOrNull() ?: return null, f[3])
    }

    fun reply(id: Int, error: String?, value: String = ""): String =
        if (error == null) listOf(MARK, "$id", "ok", oneLine(value)).joinToString("\t").trimEnd('\t') else "$MARK\t$id\tfail\t${oneLine(error)}"

    private fun oneLine(text: String) = text.replace(Regex("\\s+"), " ").trim()

    fun parse(line: String): Reply? {
        val f = line.trimEnd('\r').split('\t', limit = 4)
        if (f.size < 3 || f[0] != MARK) return null
        val id = f[1].toIntOrNull() ?: return null
        val rest = f.getOrNull(3).orEmpty()
        return if (f[2] == "ok") Reply(id, null, rest) else Reply(id, rest.ifEmpty { "failed" })
    }

    /** One line, without reading past it: a file's bytes may follow. Null at the end. */
    fun line(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) return out.toString("UTF-8")
            out.write(b)
        }
    }

    /**
     * [size] bytes of [input] to [to]. When that takes no more, the rest is
     * read all the same, as the next line comes after it. False: the input
     * ended before.
     */
    fun pass(input: InputStream, size: Long, to: OutputStream?): Boolean {
        val buffer = ByteArray(64 * 1024)
        var left = size
        var open = to
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) return false
            left -= n
            try {
                open?.write(buffer, 0, n)
            } catch (_: IOException) {
                open = null
            }
        }
        return true
    }

    private val SESSION = Regex("Success: created install session \\[(\\d+)]")

    /** The id in what `install-create` prints, or null. */
    fun session(output: String): String? = SESSION.find(output)?.groupValues?.get(1)

    /**
     * Android's reason in a package command's [output], or null when it
     * worked. An exception's text follows "Exception occurred while
     * executing" and comes before a stack trace; some versions end with 0
     * after "Failure" all the same.
     */
    fun failure(exit: Int, output: String): String? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val exception = lines.firstOrNull { EXCEPTION.containsMatchIn(it) }
        if (exception != null) return exception.replace(EXCEPTION, "").ifEmpty { exception }
        lines.firstOrNull { it.startsWith("Failure") || it.startsWith("Error") }?.let { return it }
        return if (exit == 0) null else lines.firstOrNull() ?: "exit code $exit"
    }

    /** What Android's list of paired devices calls the key in [publicKey] (adbkey.pub), as in AdbDebuggingManager. */
    fun fingerprint(publicKey: String): String = MessageDigest.getInstance("MD5")
        .digest(Base64.getMimeDecoder().decode(publicKey.trim().split(Regex("\\s+"))[0]))
        .joinToString(":") { "%02X".format(it) }

    private val EXCEPTION = Regex("^[\\w.$]+(Exception|Error): ?")
}
