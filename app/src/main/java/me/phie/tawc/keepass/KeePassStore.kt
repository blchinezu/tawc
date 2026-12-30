package me.phie.tawc.keepass

import android.content.Context
import android.util.Log
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.util.atomicWriteText
import me.phie.tawc.sync.SlowKey
import me.phie.tawc.terminal.SshPasswords
import org.json.JSONObject
import java.io.File

/**
 * A distro's [KeePassVault], `<distros>/<id>/keepassxc.json`: beside the
 * launcher store, not in it, as that is part of exports and sync. When
 * the passwords had to go, it says [why][Lost] instead. Reads and writes files.
 */
internal class KeePassStore(val file: File, private val seal: SshPasswords.Seal = SshPasswords.KeystoreSeal) {
    /** Why saved passwords are gone. */
    enum class Lost {
        /** Fingerprints were added or removed: Android dropped the key. */
        FINGERPRINTS,
        /** The lock password was changed on another device, or without the old one. */
        PASSWORD,
        /** Too many wrong lock passwords. */
        TRIES,
    }

    fun load(): KeePassVault? = synchronized(guard) { read()?.let(KeePassVault::parse) }

    fun lost(): Lost? = synchronized(guard) {
        val o = runCatching { JSONObject(read() ?: return null) }.getOrNull() ?: return null
        Lost.entries.firstOrNull { it.name == o.optString("lost") }
    }

    /** One without databases is dropped. */
    fun save(vault: KeePassVault) = synchronized(guard) {
        if (vault.databases.isEmpty()) file.delete() else atomicWriteText(file, vault.toJson())
        Unit
    }

    /** Saves what [change] makes of it, if it is still there; what it is then. */
    fun update(change: (KeePassVault) -> KeePassVault): KeePassVault? = synchronized(guard) {
        val old = load() ?: return null
        change(old).also { if (it != old) save(it) }
    }

    fun drop(why: Lost) = synchronized(guard) {
        if (load() != null) atomicWriteText(file, JSONObject().put("lost", why.name).toString())
    }

    private fun read(): String? = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()

    // --- Behind the lock password ---

    /** Puts [key] behind the lock password [text]. Slow. */
    fun lockWith(text: String, key: ByteArray, rounds: Int = ROUNDS): KeePassVault.Lock.Password {
        val salt = Gcm.newKey()
        val sealed = seal.close(Gcm.seal(SlowKey.derive(text, salt, rounds), key))
        return KeePassVault.Lock.Password(KeePassVault.base64(salt), rounds, KeePassVault.base64(sealed))
    }

    /** The key, or null if [text] isn't what it was locked with. Slow. */
    fun open(lock: KeePassVault.Lock.Password, text: String): ByteArray? {
        val salt = KeePassVault.unbase64(lock.salt) ?: return null
        val sealed = KeePassVault.unbase64(lock.key)?.let(seal::open) ?: return null
        return Gcm.open(SlowKey.derive(text, salt, lock.rounds), sealed)
    }

    companion object {
        const val FILE = "keepassxc.json"
        /** As for the sync passphrase. */
        private const val ROUNDS = 600_000

        /** The lock password alone guards all of the user's passwords here. */
        const val MIN_LOCK_PASSWORD = 8

        /** Process-wide: instances are made ad hoc. */
        private val guard = Any()

        fun of(context: Context, installId: String) =
            KeePassStore(File(InstallationStore(context).installationDir(installId), FILE))

        fun all(context: Context): List<KeePassStore> = InstallationStore(context).list().map { of(context, it.id) }

        /** Those behind the lock password. */
        fun behindPassword(context: Context): List<KeePassStore> =
            all(context).filter { it.load()?.lock is KeePassVault.Lock.Password }

        /** The lock password was [old] and is [new] now. Slow. */
        fun passwordChanged(context: Context, old: String, new: String) = moveAll(behindPassword(context), old, new)

        internal fun moveAll(stores: List<KeePassStore>, old: String, new: String, rounds: Int = ROUNDS) {
            for (store in stores) {
                val lock = store.load()?.lock as? KeePassVault.Lock.Password ?: continue
                val key = store.open(lock, old) ?: continue
                val moved = store.lockWith(new, key, rounds)
                store.update { if (it.lock == lock) it.copy(lock = moved) else it }
                Log.i("tawc", "keepassxc: saved passwords follow the new lock password")
            }
        }
    }
}

/**
 * Wrong lock passwords in a row, on disk, so that ending TAWC gives no new
 * tries. All places that ask for the lock password count while saved
 * database passwords are behind it; after [MAX] those are deleted.
 */
internal class WrongTries(private val file: File) {
    private val count: Int get() = runCatching { file.readText().trim().toInt() }.getOrDefault(0)

    /** What came of a try; [left]: tries before the saved passwords go, null where there are none. */
    class Result(val right: Boolean, val left: Int?)

    /** Counted before [check] says what it was. Slow. */
    fun check(stores: () -> List<KeePassStore>, check: () -> Boolean): Result {
        val behind = stores()
        if (behind.isEmpty()) {
            file.delete()
            return Result(check(), null)
        }
        val now = count + 1
        atomicWriteText(file, now.toString())
        if (check()) {
            file.delete()
            return Result(true, null)
        }
        if (now < MAX) return Result(false, MAX - now)
        behind.forEach { it.drop(KeePassStore.Lost.TRIES) }
        file.delete()
        return Result(false, 0)
    }

    companion object {
        const val MAX = 5

        fun of(context: Context) = WrongTries(File(context.filesDir, "lock-wrong-tries"))
    }
}
