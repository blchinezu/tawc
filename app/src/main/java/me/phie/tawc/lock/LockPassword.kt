package me.phie.tawc.lock

import android.content.Context
import me.phie.tawc.install.util.atomicWriteText
import me.phie.tawc.sync.Json
import me.phie.tawc.sync.SlowKey
import me.phie.tawc.sync.SyncItem
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * TAWC's own password for locked distros and tiles, for devices without a
 * screen lock (notes/distro-lock.md "The lock password"). One for the whole
 * device, `files/lock-password`, and through sync the same on all: the
 * newest counts. Only a slow hash of it is kept.
 */
class LockPassword internal constructor(private val file: File, private val rounds: Int = ROUNDS) {
    constructor(context: Context) : this(File(context.filesDir, "lock-password"))

    private class Saved(
        val item: SyncItem,
        /** This device had no screen lock: one set up since doesn't open anything until the password was given once more. */
        val usedHere: Boolean,
    )

    val stamp: String get() = "${file.lastModified()} ${file.length()}"

    val isSet: Boolean get() = load() != null

    val usedHere: Boolean get() = load()?.usedHere == true

    fun setUsedHere(yes: Boolean) = synchronized(lock) {
        load()?.let { if (it.usedHere != yes) save(Saved(it.item, yes)) }
        Unit
    }

    /** Slow. */
    fun set(text: String, usedHere: Boolean, now: Long = System.currentTimeMillis()) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val data = JSONObject().put("salt", base64(salt)).put("rounds", rounds).put("hash", base64(SlowKey.derive(text, salt, rounds)))
        synchronized(lock) { save(Saved(SyncItem(SyncItem.stamp(now, load()?.item), "", Json.canonical(data)), usedHere)) }
    }

    /** Slow. */
    fun matches(text: String): Boolean {
        val hash = load()?.item?.let(::hashOf) ?: return false
        return MessageDigest.isEqual(hash.value, SlowKey.derive(text, hash.salt, hash.rounds))
    }

    /** Takes [theirs], from another device, if it is newer than the one here. Returns the one here then, null for none. */
    fun newest(theirs: SyncItem?, usedHere: () -> Boolean): SyncItem? = synchronized(lock) {
        val here = load()
        if (theirs == null || !theirs.newerThan(here?.item) || hashOf(theirs) == null) return here?.item
        save(Saved(theirs, here?.usedHere == true || usedHere()))
        theirs
    }

    private fun load(): Saved? = runCatching {
        val o = JSONObject(file.readText())
        val item = SyncItem(o.getLong("t"), o.getString("by"), Json.canonical(o.getJSONObject("d")))
        Saved(item, o.optBoolean("usedHere")).takeIf { hashOf(item) != null }
    }.getOrNull()

    private fun save(s: Saved) = atomicWriteText(
        file, JSONObject().put("t", s.item.time).put("by", s.item.by).put("d", s.item.json()).put("usedHere", s.usedHere).toString(),
    )

    private class Hash(val value: ByteArray, val salt: ByteArray, val rounds: Int)

    companion object {
        const val MIN_LENGTH = 4
        private const val ROUNDS = 200_000
        private val SANE_ROUNDS = 1_000..5_000_000

        /** Process-wide: instances are made ad hoc. */
        private val lock = Any()

        private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        private fun hashOf(item: SyncItem): Hash? = runCatching {
            val o = item.json()!!
            fun bytes(key: String) = Base64.getDecoder().decode(o.getString(key))
            Hash(bytes("hash"), bytes("salt"), o.getInt("rounds")).takeIf { it.value.size == 32 && it.salt.isNotEmpty() && it.rounds in SANE_ROUNDS }
        }.getOrNull()
    }
}

/** Slows down guessing: a few tries, then each wrong one costs a wait. Pure. */
internal class LockTries {
    private var wrong = 0
    private var until = 0L

    /** How long until the next try, in ms. */
    fun wait(now: Long): Long = (until - now).coerceAtLeast(0)

    fun tried(right: Boolean, now: Long) {
        wrong = if (right) 0 else wrong + 1
        if (wrong >= FREE) until = now + WAIT_MS
    }

    private companion object {
        const val FREE = 5
        const val WAIT_MS = 30_000L
    }
}
