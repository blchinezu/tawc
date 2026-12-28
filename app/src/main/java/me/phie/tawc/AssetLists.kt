package me.phie.tawc

import android.content.Context

/**
 * `assets.list`, one at a time. Android keeps the position of a listing in the
 * open APK, which all contexts share (libziparchive, `CdEntryMapZip32`): two
 * at once leave files out of both without an error.
 */
object AssetLists {
    /** Names in the folder [path]; empty for a file, too. */
    @Synchronized
    fun of(context: Context, path: String): List<String> = context.assets.list(path).orEmpty().toList()
}
