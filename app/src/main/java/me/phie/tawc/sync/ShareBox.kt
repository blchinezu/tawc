package me.phie.tawc.sync

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A key made from what a user types: slow on purpose, for each guess as well. */
object SlowKey {
    fun derive(text: String, salt: ByteArray, rounds: Int): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(text.toCharArray(), salt, rounds, 256)).encoded
}

/**
 * Encrypts the files of a share with a key made from the [Passphrase]
 * (notes/sync.md "Encryption"): nobody without it can read one, change one
 * or make one up. A file is a [Header] in plain, which says how the key is
 * made, and AES-GCM. What a file is called goes in as well, so one can't be
 * passed off as another. Pure.
 */
class ShareBox private constructor(val salt: Salt, key: ByteArray) {
    /** How the key is made from the passphrase. Of several, every device writes with the first in order. */
    data class Salt(val hex: String, val rounds: Int) : Comparable<Salt> {
        override fun compareTo(other: Salt): Int = compareValuesBy(this, other, { -it.rounds }, { it.hex })

        internal val bytes: ByteArray get() = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    /** [check] tells another passphrase from a damaged file. */
    class Header(val salt: Salt, internal val check: ByteArray)

    /** Written by a newer TAWC in a way this one can't read. */
    class TooNew : Exception()

    private val fileKey = hmac(key, "file")
    private val iconKey = hmac(key, "icon")
    private val iconIvKey = hmac(key, "icon iv")
    private val nameKey = hmac(key, "icon name")
    private val check = hmac(key, "check").copyOf(CHECK_BYTES)
    private val header: ByteArray =
        ByteBuffer.allocate(HEADER_BYTES).put(MAGIC).put(FORMAT).putInt(salt.rounds).put(salt.bytes).put(check).array()

    fun fits(header: Header): Boolean = header.salt == salt && header.check.contentEquals(check)

    fun close(name: String, plain: ByteArray): ByteArray =
        close(fileKey, name, plain, ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) })

    /** Null for a damaged file, one that was changed, or another's. */
    fun open(name: String, file: ByteArray): ByteArray? = open(fileKey, name, file)

    /** What the icon with this [Json.hash] is called: its own hash could tell which one it is. */
    fun iconName(hash: String): String = hex(hmac(nameKey, hash)).take(32)

    /** The same on every device, so Syncthing never has two versions of one icon. The IV is only ever used for this content. */
    fun closeIcon(hash: String, icon: ByteArray): ByteArray = close(iconKey, iconName(hash), icon, hmac(iconIvKey, hash).copyOf(IV_BYTES))

    fun openIcon(hash: String, file: ByteArray): ByteArray? = open(iconKey, iconName(hash), file)

    private fun close(key: ByteArray, name: String, plain: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        cipher.updateAAD(name.toByteArray())
        return header + iv + cipher.doFinal(plain)
    }

    private fun open(key: ByteArray, name: String, file: ByteArray): ByteArray? = runCatching {
        if (!file.copyOf(HEADER_BYTES).contentEquals(header)) return null
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, file, HEADER_BYTES, IV_BYTES))
        cipher.updateAAD(header)
        cipher.updateAAD(name.toByteArray())
        val from = HEADER_BYTES + IV_BYTES
        cipher.doFinal(file, from, file.size - from)
    }.getOrNull()

    companion object {
        const val ROUNDS = 600_000
        private const val CIPHER = "AES/GCM/NoPadding"
        private val MAGIC = "TAWCSYNC".toByteArray()
        /** 1 was plain JSON, before 1.75. */
        internal const val FORMAT: Byte = 2
        private const val SALT_BYTES = 16
        private const val CHECK_BYTES = 8
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        internal val HEADER_BYTES = MAGIC.size + 1 + Int.SIZE_BYTES + SALT_BYTES + CHECK_BYTES
        private val SANE_ROUNDS = 1_000..5_000_000
        private val made = ConcurrentHashMap<String, ShareBox>()

        /** Slow the first time. */
        fun of(passphrase: String, salt: Salt): ShareBox =
            made.getOrPut(Json.hash("${salt.rounds} ${salt.hex} $passphrase")) { ShareBox(salt, SlowKey.derive(passphrase, salt.bytes, salt.rounds)) }

        /** Null for anything else than an encrypted file of a share. Throws [TooNew]. */
        fun header(file: ByteArray): Header? {
            if (file.size <= MAGIC.size || !file.copyOf(MAGIC.size).contentEquals(MAGIC)) return null
            if (file[MAGIC.size] > FORMAT) throw TooNew()
            if (file[MAGIC.size] != FORMAT || file.size < HEADER_BYTES + IV_BYTES + TAG_BITS / 8) return null
            val rest = ByteBuffer.wrap(file, MAGIC.size + 1, HEADER_BYTES - MAGIC.size - 1)
            val rounds = rest.getInt().takeIf { it in SANE_ROUNDS } ?: return null
            val salt = ByteArray(SALT_BYTES).also { rest.get(it) }
            return Header(Salt(hex(salt), rounds), ByteArray(CHECK_BYTES).also { rest.get(it) })
        }

        internal fun hmac(key: ByteArray, text: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray())

        internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}
