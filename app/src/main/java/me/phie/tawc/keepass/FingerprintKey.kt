package me.phie.tawc.keepass

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Keys in Android's keystore that work once for each fingerprint, never for
 * the PIN, and that Android drops when fingerprints change. They can only
 * decrypt: a key is made here, used for what it guards, and put there, so
 * that saving a password needs no fingerprint.
 */
internal object FingerprintKey {
    private const val STORE = "AndroidKeyStore"
    private const val PREFIX = "tawc-keepassxc-"

    /** A fingerprint (Android's "strong biometric") is set up here. */
    fun isUsable(context: Context): Boolean {
        val manager = context.getSystemService(BiometricManager::class.java) ?: return false
        val can = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            manager.canAuthenticate()
        }
        return can == BiometricManager.BIOMETRIC_SUCCESS
    }

    /** Puts [secret] behind the fingerprint. */
    fun lock(secret: ByteArray): KeePassVault.Lock.Fingerprint {
        val key = Gcm.newKey()
        val sealed = Gcm.seal(key, secret)
        val alias = PREFIX + java.util.UUID.randomUUID()
        val rules = KeyProtection.Builder(KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            // Without a time given: for each use, and only a strong biometric counts.
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            }
            .build()
        store().setEntry(alias, KeyStore.SecretKeyEntry(SecretKeySpec(key, "AES")), rules)
        return KeePassVault.Lock.Fingerprint(alias, KeePassVault.base64(sealed))
    }

    /** Android has no key for it any more. */
    class Gone : Exception()

    /** For the prompt, which makes it work; then [open]. */
    fun cipher(lock: KeePassVault.Lock.Fingerprint): Cipher {
        val sealed = KeePassVault.unbase64(lock.key) ?: throw Gone()
        try {
            val key = store().getKey(lock.alias, null) as? SecretKey ?: throw Gone()
            return Cipher.getInstance(Gcm.CIPHER).apply { init(Cipher.DECRYPT_MODE, key, Gcm.parameters(sealed)) }
        } catch (_: KeyPermanentlyInvalidatedException) {
            throw Gone()
        } catch (e: UnrecoverableKeyException) {
            // With a cause it is the keystore that has a problem, not the key.
            throw if (e.cause == null) Gone() else e
        }
    }

    fun open(lock: KeePassVault.Lock.Fingerprint, cipher: Cipher): ByteArray {
        val sealed = KeePassVault.unbase64(lock.key)!!
        return cipher.doFinal(sealed, Gcm.IV_BYTES, sealed.size - Gcm.IV_BYTES)
    }

    /** Drops the keys nothing is behind any more. */
    fun prune(context: Context) {
        val used = KeePassStore.all(context).mapNotNull { (it.load()?.lock as? KeePassVault.Lock.Fingerprint)?.alias }.toSet()
        val store = store()
        store.aliases().toList().filter { it.startsWith(PREFIX) && it !in used }.forEach(store::deleteEntry)
    }

    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }
}
