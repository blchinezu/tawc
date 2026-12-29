package me.phie.tawc.sync

import android.content.Context
import me.phie.tawc.install.util.atomicWriteBytes
import me.phie.tawc.terminal.SshPasswords
import me.phie.tawc.terminal.SshSecrets
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** What the user typed on this device to have its distros synced: everything in a share is encrypted with it ([ShareBox]). */
data class Passphrase(
    val text: String,
    /** [PasswordBox.id]s and [ShareBox.Salt]s of other devices' passphrases that this one replaces. */
    val replaces: Set<String> = emptySet(),
    /** Made up once on this device and kept with a new [text], for [mark] and [salt]. */
    private val own: String = SyncConfig.newId(32),
) {
    /** To tell by whether passwords were changed here, without saying anything about them. */
    fun mark(secrets: SshSecrets): String = own(secrets.toJson())

    /** For a share that has none yet; the same for all of this device's. */
    fun salt(rounds: Int): ShareBox.Salt = ShareBox.Salt(own("salt $text"), rounds)

    private fun own(text: String): String = ShareBox.hex(ShareBox.hmac(own.toByteArray(), text)).take(32)

    /** Not for logs. */
    override fun toString() = "Passphrase"

    /** The passphrase, encrypted for this device; one for all its distros. */
    class Store internal constructor(private val file: File, private val seal: SshPasswords.Seal) {
        constructor(context: Context) : this(File(context.filesDir, "sync-passphrase"), SshPasswords.KeystoreSeal)

        val stamp: String get() = "${file.lastModified()} ${file.length()}"

        /** Null for none, or one this device can't read any more. */
        fun load(): Passphrase? = runCatching {
            val o = JSONObject(seal.open(file.readBytes())!!.decodeToString())
            val replaces = o.optJSONArray("replaces")
            Passphrase(o.getString("text"), (0 until (replaces?.length() ?: 0)).map { replaces!!.getString(it) }.toSet(), o.getString("own"))
        }.getOrNull()

        fun save(p: Passphrase) = atomicWriteBytes(
            file,
            seal.close(JSONObject().put("text", p.text).put("replaces", JSONArray(p.replaces)).put("own", p.own).toString().toByteArray()),
        )
    }

    /** What a share says about a new text. */
    class Fit(
        /** Other devices have a different one, by what [replaces] calls it. */
        val others: Set<String>,
        /** All that the new one takes the place of, if the user goes on with it. */
        val replaces: Set<String>,
    )

    companion object {
        const val MIN_LENGTH = 8

        /**
         * [contents] of the share as read with [text], null when it can't be
         * read now; [state] of the distro. The files of the other devices
         * decide. Only without any, the passwords' own item does, if another
         * device made it.
         */
        fun fit(text: String, contents: SyncFolder.Contents?, state: SyncState?, device: String): Fit {
            val files = contents?.files.orEmpty().filter { it.device != device }
            val item = (files.map { it.items[SyncKey.PASSPHRASE] } + state?.items?.get(SyncKey.PASSPHRASE)).filterNotNull().maxByOrNull { it.version }
            val old = item?.json()?.takeIf { PasswordBox.of(it, text) == null }?.let { setOf(PasswordBox.id(it)) }.orEmpty()
            val shut = contents?.shut.orEmpty()
            return Fit(if (files.isEmpty() && item?.by != device) shut + old else shut, shut + old)
        }
    }
}

/**
 * Encrypts the passwords in a share once more, so that what a distro
 * remembers of it ([SyncState]) doesn't have them in plain (PBKDF2,
 * AES-GCM with the passphrase). The share's [SyncKey.PASSPHRASE] item has
 * the salt, and a text to tell the right passphrase by.
 */
class PasswordBox private constructor(private val key: ByteArray) {
    fun seal(name: String, text: String): String {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        // One tile's can't be passed off as another's.
        cipher.updateAAD(name.toByteArray())
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()))
    }

    fun open(name: String, sealed: String?): String? = runCatching {
        val bytes = Base64.getDecoder().decode(sealed!!)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        cipher.updateAAD(name.toByteArray())
        cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES).decodeToString()
    }.getOrNull()

    companion object {
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val CHECK = "tawc"

        /** Slow on purpose: about half a second on a phone, for each guess as well. */
        internal const val ROUNDS = ShareBox.ROUNDS
        private val SANE_ROUNDS = 1_000..5_000_000
        private val made = ConcurrentHashMap<String, PasswordBox>()

        /** The box of a share's [item], or null when [passphrase] isn't its. Slow the first time. */
        fun of(item: JSONObject, passphrase: String): PasswordBox? {
            val rounds = item.optInt("rounds")
            if (rounds !in SANE_ROUNDS) return null
            val salt = runCatching { Base64.getDecoder().decode(item.getString("salt")) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
            val box = derive(passphrase, salt, rounds)
            return box.takeIf { it.open(SyncKey.PASSPHRASE, item.optString("check")) == CHECK }
        }

        /** The item of a new share. */
        fun new(passphrase: String, rounds: Int = ROUNDS): JSONObject {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return JSONObject().put("salt", Base64.getEncoder().encodeToString(salt)).put("rounds", rounds)
                .put("check", derive(passphrase, salt, rounds).seal(SyncKey.PASSPHRASE, CHECK))
        }

        fun id(item: JSONObject): String = item.optString("salt")

        private fun derive(passphrase: String, salt: ByteArray, rounds: Int): PasswordBox =
            made.getOrPut(Json.hash("$rounds ${Base64.getEncoder().encodeToString(salt)} $passphrase")) {
                PasswordBox(SlowKey.derive(passphrase, salt, rounds))
            }
    }
}

/**
 * The passwords of SSH tiles as items of their own ([SyncKey.PASSWORDS] and
 * the tile's name). With another [Passphrase] than the one they were
 * encrypted with, nothing goes in or out. Pure.
 */
class PasswordSync(
    private val device: String,
    private val now: Long,
    private val passphrase: Passphrase,
    private val rounds: Int = PasswordBox.ROUNDS,
) {
    enum class State {
        /** Neither here nor there. */
        NONE,
        SYNCED,
        /** The other devices have a different one. */
        OTHER_PASSPHRASE,
    }

    class Result(
        val items: Map<String, SyncItem>,
        val applied: Map<String, Applied>,
        val state: State,
        /** What is to be saved here, by entry id. */
        val here: Map<String, SshSecrets?>,
        /** Entry ids of tiles whose passwords are there but can't be read here. */
        val waiting: Set<String> = emptySet(),
    )

    /**
     * [here] and [editedAt] as [SshPasswords.edit] has them; [items] and
     * [applied] with those of the tiles, as of this pass.
     */
    fun merge(
        here: Map<String, SshSecrets?>,
        editedAt: Long,
        /** Entry ids of the SSH tiles here. */
        tiles: Set<String>,
        items: Map<String, SyncItem>,
        applied: Map<String, Applied>,
        remote: Map<String, SyncItem>,
    ): Result {
        val mine = HashMap(items.filterKeys(::handles))
        for ((key, item) in remote) if (handles(key) && item.newerThan(mine[key])) mine[key] = item
        val done = HashMap(applied.filterKeys(::handles))
        val idOf = applied.entries.filter { it.key.startsWith(SyncKey.TILE) && it.value.localId in tiles }
            .associate { it.key.removePrefix(SyncKey.TILE) to it.value.localId!! }

        // They go with their tile, whatever the passphrase.
        for ((key, item) in mine.filterKeys { it.startsWith(SyncKey.PASSWORDS) }) {
            if (item.deleted || items[SyncKey.TILE + key.removePrefix(SyncKey.PASSWORDS)]?.deleted != true) continue
            mine[key] = SyncItem(SyncItem.stamp(now, item), device, null)
        }
        done.keys.retainAll { it == SyncKey.PASSPHRASE || it.removePrefix(SyncKey.PASSWORDS) in idOf }

        val any = idOf.any { (name, id) -> here[id]?.isEmpty == false || mine[SyncKey.PASSWORDS + name]?.deleted == false }
        fun shut(state: State) = Result(
            mine, done, if (any) state else State.NONE, here,
            waiting = idOf.filter { (name, _) ->
                mine[SyncKey.PASSWORDS + name].let { it != null && !it.deleted && it.version != done[SyncKey.PASSWORDS + name]?.version }
            }.values.toSet(),
        )
        if (idOf.isEmpty()) return shut(State.NONE)
        val typed = passphrase
        val lock = mine[SyncKey.PASSPHRASE]
        val present = lock?.json()
        val box = present?.let { PasswordBox.of(it, typed.text) } ?: run {
            if (present != null && PasswordBox.id(present) !in typed.replaces) return shut(State.OTHER_PASSPHRASE)
            // Nothing to encrypt, no passphrase to agree on.
            if (!any && present == null) return shut(State.NONE)
            val new = PasswordBox.new(typed.text, rounds)
            mine[SyncKey.PASSPHRASE] = SyncItem(SyncItem.stamp(now, lock), device, Json.canonical(new))
            PasswordBox.of(new, typed.text)!!
        }

        val next = LinkedHashMap(here)
        for ((name, id) in idOf) {
            val key = SyncKey.PASSWORDS + name
            val local = here[id] ?: SshSecrets()
            // Not the same as none.
            val unreadable = id in here && here[id] == null
            val item = mine[key]
            val theirs = item?.json()?.let { box.open(key, it.optString("box")) }?.let { runCatching { SshSecrets.fromJson(it) }.getOrNull() }
            val was = done[key]

            fun send(secrets: SshSecrets, at: Long) {
                val sent = SyncItem(at, device, Json.canonical(JSONObject().put("box", box.seal(key, secrets.toJson()))))
                if (item != null && item.newerThan(sent)) return take(next, done, key, id, theirs ?: return, item, typed)
                mine[key] = sent
                take(next, done, key, id, secrets, sent, typed)
            }

            when {
                // None there, or only for a passphrase of before.
                theirs == null -> {
                    if (!local.isEmpty) send(local, SyncItem.stamp(now, item))
                    else if (item?.deleted == false) mine[key] = SyncItem(SyncItem.stamp(now, item), device, null)
                }
                // The first time here: what both have is theirs.
                was?.here != true || unreadable -> {
                    val both = theirs.or(local)
                    if (both == theirs) take(next, done, key, id, theirs, item, typed) else send(both, SyncItem.stamp(now, item))
                }
                // Later than the version last dealt with here: there may be a newer one, from while the passphrase was missing.
                was.hash != typed.mark(local) && theirs != local ->
                    send(local, maxOf(editedAt.takeIf { it > 0 } ?: now, (was.version?.time ?: 0) + 1))
                was.version != item.version || was.hash != typed.mark(local) -> take(next, done, key, id, theirs, item, typed)
            }
        }
        return Result(mine, done, if (any) State.SYNCED else State.NONE, next)
    }

    private fun take(
        next: MutableMap<String, SshSecrets?>, done: MutableMap<String, Applied>,
        key: String, id: String, secrets: SshSecrets, item: SyncItem, passphrase: Passphrase,
    ) {
        next[id] = secrets
        done[key] = Applied(version = item.version, hash = passphrase.mark(secrets))
    }

    companion object {
        fun handles(key: String): Boolean = key == SyncKey.PASSPHRASE || key.startsWith(SyncKey.PASSWORDS)
    }
}
