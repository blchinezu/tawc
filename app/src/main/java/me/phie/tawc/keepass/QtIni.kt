package me.phie.tawc.keepass

import java.nio.ByteBuffer

/**
 * Reads the values of a Qt settings file (`QSettings::IniFormat`) that
 * [KeePassXc] needs: lists of strings and a `QVariantHash` of strings.
 * Pure; what it can't read is left out.
 */
internal object QtIni {
    /** The raw value of [key] in [group]. */
    fun raw(text: String, key: String, group: String = "General"): String? {
        var here = false
        for (line in text.lineSequence()) {
            if (line.startsWith("[")) here = line.trimEnd() == "[$group]"
            else if (here && line.startsWith("$key=")) return line.substring(key.length + 1)
        }
        return null
    }

    /** `/a/b.kdbx, "/c, d.kdbx"`; one string is a list of one. */
    fun strings(raw: String): List<String> =
        split(raw).filter { it.isNotEmpty() && !it.startsWith("@Invalid(") }.map { if (it.startsWith("@@")) it.substring(1) else it }

    /** `@Variant(...)`: a QVariantHash as QDataStream wrote it for Qt 4.0. */
    fun stringMap(raw: String): Map<String, String> {
        val value = split(raw).singleOrNull() ?: return emptyMap()
        if (!value.startsWith(VARIANT) || !value.endsWith(")") || value.any { it.code > 0xff }) return emptyMap()
        val bytes = ByteBuffer.wrap(value.substring(VARIANT.length, value.length - 1).toByteArray(Charsets.ISO_8859_1))
        val found = LinkedHashMap<String, String>()
        runCatching {
            if (bytes.int != TYPE_HASH) return emptyMap()
            repeat(bytes.int) {
                val key = string(bytes)
                check(bytes.int == TYPE_STRING)
                found[key] = string(bytes)
            }
        }
        return found
    }

    /** UTF-16 with its length in bytes before it, -1 for a null string. */
    private fun string(from: ByteBuffer): String {
        val length = from.int
        if (length == -1) return ""
        check(length in 0..from.remaining())
        return ByteArray(length).also(from::get).toString(Charsets.UTF_16BE)
    }

    /** As Qt's `iniUnescapedStringList`. */
    private fun split(raw: String): List<String> {
        val out = ArrayList<String>()
        val now = StringBuilder()
        // Where trailing blanks may be cut: not within quotes, nor escaped ones.
        var kept = 0
        var quoted = false
        var i = 0
        fun end() {
            var n = now.length
            while (n > kept && now[n - 1].isBlank()) n--
            out += now.substring(0, n)
            now.setLength(0)
            kept = 0
        }
        while (i < raw.length) {
            val c = raw[i++]
            when {
                c == '\\' && i < raw.length -> {
                    val e = raw[i++]
                    if (e == 'x' || e in '0'..'7') {
                        val radix = if (e == 'x') 16 else 8
                        val from = if (e == 'x') i else i - 1
                        while (i < raw.length && raw[i].isDigitOf(radix)) i++
                        raw.substring(from, i).toIntOrNull(radix)?.let { now.append(it.toChar()) }
                    } else {
                        ESCAPES[e]?.let(now::append)
                    }
                    kept = now.length
                }
                c == '"' -> {
                    quoted = !quoted
                    kept = now.length
                }
                quoted -> now.append(c)
                c == ',' -> end()
                now.isEmpty() && kept == 0 && c.isBlank() -> Unit
                else -> now.append(c)
            }
        }
        end()
        return out
    }

    private fun Char.isBlank() = this == ' ' || this == '\t'

    /** Not [Char.digitToIntOrNull], which also takes other scripts' digits. */
    private fun Char.isDigitOf(radix: Int) =
        if (radix == 8) this in '0'..'7' else this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private const val VARIANT = "@Variant("
    private const val TYPE_STRING = 10
    private const val TYPE_HASH = 28
    private val ESCAPES = mapOf(
        'a' to '\u0007', 'b' to '\b', 'f' to '\u000c', 'n' to '\n', 'r' to '\r', 't' to '\t', 'v' to '\u000b',
        '"' to '"', '?' to '?', '\'' to '\'', '\\' to '\\',
    )
}
