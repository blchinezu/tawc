package me.phie.tawc.debloat

import java.security.MessageDigest
import java.util.Base64

/**
 * The lines between TAWC and [ShellHelper]: `id verb user target` one
 * way, `TAWC id ok` or `TAWC id fail reason` back, tab-separated. The
 * mark tells answers from whatever adb prints.
 */
internal object ShellWire {
    private const val MARK = "TAWC"
    /** A package, a number or a key's fingerprint. */
    private val TARGET = Regex("[A-Za-z0-9_.:]+")

    data class Request(val id: Int, val verb: String, val user: Int, val target: String) {
        fun line(): String = "$id\t$verb\t$user\t$target"
    }

    /** [error] null: it worked. */
    data class Reply(val id: Int, val error: String?)

    fun request(line: String): Request? {
        val f = line.trimEnd('\r').split('\t')
        if (f.size != 4 || !f[3].matches(TARGET)) return null
        return Request(f[0].toIntOrNull() ?: return null, f[1], f[2].toIntOrNull() ?: return null, f[3])
    }

    fun reply(id: Int, error: String?): String =
        if (error == null) "$MARK\t$id\tok" else "$MARK\t$id\tfail\t${error.replace(Regex("\\s+"), " ").trim()}"

    fun parse(line: String): Reply? {
        val f = line.trimEnd('\r').split('\t', limit = 4)
        if (f.size < 3 || f[0] != MARK) return null
        val id = f[1].toIntOrNull() ?: return null
        return Reply(id, if (f[2] == "ok") null else f.getOrNull(3).orEmpty().ifEmpty { "failed" })
    }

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
