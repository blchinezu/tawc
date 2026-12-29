package me.phie.tawc.lock

/**
 * The windows of tiles that ask each time they come back ([LockCover]), by
 * window id, and those of them that wait behind a cover with what they ask
 * for ([W]). Pure, so it is unit-tested; main thread.
 */
internal class TileWindows<W>(
    /** The last window of the tile with this key left the screen. */
    private val left: (key: String) -> Unit,
) {
    private val shown = HashMap<String, String>()

    /** Outlives the Activity: Android may drop that and make a new one for the window. */
    val waiting = HashMap<String, W>()

    fun shown(window: String, key: String) {
        val before = shown.put(window, key)
        if (before != null && before != key) leave(before)
    }

    fun hidden(window: String) {
        shown.remove(window)?.let(::leave)
    }

    /** The window closed, or its tile doesn't ask any more. */
    fun forget(window: String) {
        waiting -= window
        hidden(window)
    }

    private fun leave(key: String) {
        if (key !in shown.values) left(key)
    }
}
