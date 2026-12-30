package me.phie.tawc.keepass

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What opens a database: [password], or [keyFile], or both. */
internal class DatabaseLogin(val file: String, val keyFile: String, val password: String) {
    val name: String get() = file.substringAfterLast('/')

    /** Not for logs. */
    override fun toString() = "DatabaseLogin"
}

/**
 * The saved passwords of KeePassXC's databases in one distro. Each is
 * encrypted with one random key, and that key with what the user has to
 * give: [lock]. So one answer opens all of them, another password can be
 * changed without the others, and one is dropped without asking. Pure.
 */
internal data class KeePassVault(val lock: Lock, val databases: List<Saved> = emptyList()) {
    sealed interface Lock {
        /** Base64, readable for this device only. */
        val key: String

        /** The key [alias] in Android's keystore opens it, for a fingerprint. */
        data class Fingerprint(val alias: String, override val key: String) : Lock

        /** TAWC's lock password opens it, by way of [salt] and [rounds]. */
        data class Password(val salt: String, val rounds: Int, override val key: String) : Lock
    }

    data class Saved(
        val file: String,
        val keyFile: String,
        /** The password, encrypted, Base64. */
        val box: String,
        /** KeePassXC doesn't take it any more. */
        val refused: Boolean = false,
    ) {
        val name: String get() = file.substringAfterLast('/')
    }

    /** There is something to open. */
    val isUsable: Boolean get() = databases.any { !it.refused }

    fun of(file: String): Saved? = databases.firstOrNull { it.file == file }

    /** What opens them, but for the refused ones. */
    fun logins(key: ByteArray): List<DatabaseLogin> = databases.filter { !it.refused }.mapNotNull { s ->
        val plain = Gcm.open(key, unbase64(s.box) ?: return@mapNotNull null, bound(s.file, s.keyFile)) ?: return@mapNotNull null
        DatabaseLogin(s.file, s.keyFile, plain.decodeToString())
    }

    /** With [login] in place of what there was for its file. */
    fun with(login: DatabaseLogin, key: ByteArray): KeePassVault {
        val box = base64(Gcm.seal(key, login.password.toByteArray(), bound(login.file, login.keyFile)))
        val new = Saved(login.file, login.keyFile, box)
        val at = databases.indexOfFirst { it.file == login.file }
        return copy(databases = if (at < 0) databases + new else databases.toMutableList().also { it[at] = new })
    }

    fun without(file: String) = copy(databases = databases.filter { it.file != file })

    /** [login] no longer opens its database, unless another password was saved meanwhile. */
    fun refused(login: DatabaseLogin, key: ByteArray): KeePassVault = copy(
        databases = databases.map { s ->
            val same = s.file == login.file && s.keyFile == login.keyFile &&
                unbase64(s.box)?.let { Gcm.open(key, it, bound(s.file, s.keyFile)) }?.decodeToString() == login.password
            if (same) s.copy(refused = true) else s
        },
    )

    fun toJson(): String = JSONObject().apply {
        when (lock) {
            is Lock.Fingerprint -> put("alias", lock.alias)
            is Lock.Password -> put("salt", lock.salt).put("rounds", lock.rounds)
        }
        put("key", lock.key)
        put(
            "databases",
            JSONArray(
                databases.map {
                    JSONObject().put("file", it.file).put("keyFile", it.keyFile).put("password", it.box)
                        .apply { if (it.refused) put("refused", true) }
                },
            ),
        )
    }.toString(2)

    companion object {
        /** Null for what isn't one. */
        fun parse(text: String): KeePassVault? = runCatching {
            val o = JSONObject(text)
            val lock = if (o.has("alias")) Lock.Fingerprint(o.getString("alias"), o.getString("key"))
            else Lock.Password(o.getString("salt"), o.getInt("rounds"), o.getString("key"))
            val list = o.getJSONArray("databases")
            KeePassVault(
                lock,
                (0 until list.length()).map(list::getJSONObject)
                    .map { Saved(it.getString("file"), it.optString("keyFile"), it.getString("password"), it.optBoolean("refused")) },
            )
        }.getOrNull()

        /** A box opens only for the files it was made for. */
        private fun bound(file: String, keyFile: String) = "$file\n$keyFile".toByteArray()

        internal fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        internal fun unbase64(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text) }.getOrNull()
    }
}

/** AES-256-GCM, the IV first. */
internal object Gcm {
    const val KEY_BYTES = 32
    const val IV_BYTES = 12
    private const val TAG_BITS = 128
    const val CIPHER = "AES/GCM/NoPadding"

    fun newKey() = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)

    fun parameters(sealed: ByteArray) = GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES)

    fun seal(key: ByteArray, plain: ByteArray, bound: ByteArray = ByteArray(0)): ByteArray {
        val iv = ByteArray(IV_BYTES).also(SecureRandom()::nextBytes)
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, bound).doFinal(plain)
    }

    /** Null with another key, or for a changed box. */
    fun open(key: ByteArray, sealed: ByteArray, bound: ByteArray = ByteArray(0)): ByteArray? = runCatching {
        cipher(Cipher.DECRYPT_MODE, key, sealed, bound).doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }.getOrNull()

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, bound: ByteArray) =
        Cipher.getInstance(CIPHER).apply {
            init(mode, SecretKeySpec(key, "AES"), parameters(iv))
            updateAAD(bound)
        }
}
