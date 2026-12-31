package me.phie.tawc.apk

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What an APK's compiled `AndroidManifest.xml` says in its first element:
 * which app it is, and which part of it. Android has no public way to read
 * that of a split APK.
 */
internal data class ManifestHead(
    val pkg: String,
    /** Null for the base. */
    val split: String?,
    /** The feature a configuration split belongs to; empty for the base. */
    val configFor: String,
) {
    companion object {
        private const val XML = 0x0003
        private const val STRINGS = 0x0001
        private const val START_ELEMENT = 0x0102
        private const val UTF8 = 0x100
        private const val NONE = -1

        /** Null when [bytes] aren't one. */
        fun read(bytes: ByteArray): ManifestHead? = try {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (u16(b, 0) != XML) null else find(b)
        } catch (_: IndexOutOfBoundsException) {
            null
        }

        private fun u16(b: ByteBuffer, at: Int) = b.getShort(at).toInt() and 0xffff

        private fun find(b: ByteBuffer): ManifestHead? {
            var at = u16(b, 2)
            var strings: ((Int) -> String?)? = null
            while (at + 8 <= b.limit()) {
                val size = b.getInt(at + 4)
                if (size < 8) return null
                when (u16(b, at)) {
                    STRINGS -> if (strings == null) strings = pool(b, at)
                    START_ELEMENT -> return element(b, at + u16(b, at + 2), strings ?: return null)
                }
                at += size
            }
            return null
        }

        /** [at]: namespace, name, where its attributes start, how large each is, how many. */
        private fun element(b: ByteBuffer, at: Int, string: (Int) -> String?): ManifestHead? {
            if (string(b.getInt(at + 4)) != "manifest") return null
            val start = at + u16(b, at + 8)
            val size = u16(b, at + 10)
            val own = HashMap<String, String>()
            for (i in 0 until u16(b, at + 12)) {
                val a = start + i * size
                // Of its own: without Android's namespace.
                if (b.getInt(a) != NONE) continue
                own[string(b.getInt(a + 4)) ?: continue] = string(b.getInt(a + 8)) ?: continue
            }
            return ManifestHead(own["package"] ?: return null, own["split"]?.ifEmpty { null }, own["configForSplit"].orEmpty())
        }

        private fun pool(b: ByteBuffer, at: Int): (Int) -> String? {
            val count = b.getInt(at + 8)
            val utf8 = b.getInt(at + 16) and UTF8 != 0
            val texts = at + b.getInt(at + 20)
            val offsets = at + u16(b, at + 2)
            return { i -> if (i !in 0 until count) null else (texts + b.getInt(offsets + 4 * i)).let { if (utf8) utf8(b, it) else utf16(b, it) } }
        }

        private fun utf16(b: ByteBuffer, start: Int): String {
            var at = start
            var n = u16(b, at)
            at += 2
            if (n and 0x8000 != 0) {
                n = (n and 0x7fff shl 16) or u16(b, at)
                at += 2
            }
            return String(b.array(), at, checked(b, at, n * 2), Charsets.UTF_16LE)
        }

        /** The length in characters comes before the one in bytes, each in one or two bytes. */
        private fun utf8(b: ByteBuffer, start: Int): String {
            var at = start
            fun length(): Int {
                val n = b.get(at++).toInt() and 0xff
                return if (n and 0x80 == 0) n else (n and 0x7f shl 8) or (b.get(at++).toInt() and 0xff)
            }
            length()
            val n = length()
            return String(b.array(), at, checked(b, at, n), Charsets.UTF_8)
        }

        private fun checked(b: ByteBuffer, at: Int, n: Int): Int = if (n < 0 || at + n > b.limit()) throw IndexOutOfBoundsException() else n
    }
}
