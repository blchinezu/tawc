package me.phie.tawc.terminal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import me.phie.tawc.install.util.atomicWriteText
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The saved passwords of one SSH tile, by route and machine ([SshRoute],
 * [SshSlot]). Each says what it is for ([SshRoute.way]): the tile's commands
 * come through the sync folder in plain text, so a changed one could
 * otherwise lead a password to another machine.
 */
data class SshSecrets(private val of: Map<String, Secret> = emptyMap()) {
    data class Secret(val password: String, val way: String) {
        override fun toString() = "Secret"
    }

    val isEmpty: Boolean get() = of.isEmpty()

    fun get(vpn: Boolean, slot: SshSlot, route: SshRoute): String? =
        of[key(vpn, slot)]?.takeIf { it.way == route.way(slot) }?.password

    fun with(vpn: Boolean, slot: SshSlot, route: SshRoute, password: String?): SshSecrets =
        SshSecrets(if (password.isNullOrEmpty()) of - key(vpn, slot) else of + (key(vpn, slot) to Secret(password, route.way(slot))))

    /** With what only [other] has. */
    fun or(other: SshSecrets) = SshSecrets(other.of + of)

    fun toJson(): String = JSONObject().apply {
        for ((k, s) in of.toSortedMap()) put(k, JSONObject().put("password", s.password).put("for", s.way))
    }.toString()

    /** Not for logs. */
    override fun toString() = "SshSecrets(${of.keys})"

    companion object {
        private fun key(vpn: Boolean, slot: SshSlot) = (if (vpn) "vpn." else "") + slot.key

        fun fromJson(text: String): SshSecrets {
            val o = JSONObject(text)
            return SshSecrets(
                buildMap {
                    for (k in o.keys()) {
                        val s = o.optJSONObject(k) ?: continue
                        put(k, Secret(s.opt("password") as? String ?: continue, s.optString("for")))
                    }
                },
            )
        }
    }
}

/**
 * The passwords of a distro's SSH tiles: `<distros>/<id>/ssh-passwords.json`,
 * entry id -> [SshSecrets], each encrypted with a key that Android's keystore
 * holds and never gives out. Beside the launcher store, not in it: that one
 * is part of a distro's export.
 */
class SshPasswords internal constructor(val file: File, private val seal: Seal) {
    /** Encrypts for this device. */
    interface Seal {
        fun close(plain: ByteArray): ByteArray
        /** Null for what this device can't read. */
        fun open(sealed: ByteArray): ByteArray?
    }

    fun get(entryId: String): SshSecrets = synchronized(lock) { read(read().opt(entryId) as? String) ?: SshSecrets() }

    fun set(entryId: String, secrets: SshSecrets) = edit { here, _ -> here + (entryId to secrets) }

    /**
     * [change] gets what is saved, by entry id (null: this device can't read
     * it), and when that was last written, 0 for never; what it returns is
     * saved instead.
     */
    fun edit(change: (here: Map<String, SshSecrets?>, at: Long) -> Map<String, SshSecrets?>) = synchronized(lock) {
        val o = read()
        val here = o.keys().asSequence().toList().associateWith { read(o.opt(it) as? String) }
        val next = change(here, file.lastModified()).filterValues { it?.isEmpty != true }
        if (next == here) return@synchronized
        for (id in here.keys - next.keys) o.remove(id)
        for ((id, secrets) in next) {
            if (secrets == null || here[id] == secrets) continue
            o.put(id, Base64.getEncoder().encodeToString(seal.close(secrets.toJson().toByteArray())))
        }
        write(o)
    }

    /** Drops those of tiles that are gone. */
    fun retain(entryIds: Set<String>) = synchronized(lock) {
        if (!file.isFile) return@synchronized
        val o = read()
        val gone = o.keys().asSequence().filter { it !in entryIds }.toList()
        if (gone.isEmpty()) return@synchronized
        gone.forEach(o::remove)
        write(o)
    }

    private fun read(sealed: String?): SshSecrets? = runCatching {
        SshSecrets.fromJson(seal.open(Base64.getDecoder().decode(sealed!!))!!.decodeToString())
    }.getOrNull()

    private fun read(): JSONObject =
        runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    private fun write(o: JSONObject) {
        if (o.length() == 0) file.delete() else atomicWriteText(file, o.toString(2))
    }

    /** AES-GCM with a key in Android's keystore, made at the first use. */
    internal object KeystoreSeal : Seal {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "tawc-ssh-passwords"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12

        private fun key(create: Boolean): SecretKey? {
            (KeyStore.getInstance(STORE).apply { load(null) }.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            if (!create) return null
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()
        }

        override fun close(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(CIPHER)
            // The keystore makes the IV itself.
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
            return cipher.iv + cipher.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray? = runCatching {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(create = false) ?: return@runCatching null, GCMParameterSpec(128, sealed, 0, IV_BYTES))
            cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        }.onFailure { Log.w("tawc", "ssh: saved passwords can't be read: ${it.javaClass.simpleName}") }.getOrNull()
    }

    companion object {
        const val FILE = "ssh-passwords.json"

        /** Process-wide: instances are made ad hoc. */
        private val lock = Any()
    }
}
