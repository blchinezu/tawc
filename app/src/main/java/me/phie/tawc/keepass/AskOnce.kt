package me.phie.tawc.keepass

/**
 * When a window of KeePassXC asks for its databases: once each time it
 * comes on the screen, if it starts then or shows a locked one. Not when
 * one gets locked while it is there: the user did that, or used something
 * else for long. But shortly after it came back that is KeePassXC, which was
 * paused in the background, catching up with its own timer. Pure.
 */
internal class AskOnce(private val clock: () -> Long) {
    private var done = false
    private var starting = false
    private var shownAt: Long? = null
    private var state: KeePassXc.Shows? = null

    /** What is shown is the splash of its start. */
    fun starts() {
        starting = true
    }

    fun shown() {
        if (shownAt == null) shownAt = clock()
    }

    /** It left the screen. */
    fun hidden() {
        shownAt = null
        done = false
        starting = false
    }

    fun title(new: KeePassXc.Shows) {
        val at = shownAt
        if (new == KeePassXc.Shows.LOCKED && state == KeePassXc.Shows.OTHER && at != null && clock() - at > CATCH_UP_MS) done = true
        state = new
    }

    fun asked() {
        done = true
    }

    val wants: Boolean get() = shownAt != null && !done && (starting || state == KeePassXc.Shows.LOCKED)

    companion object {
        const val CATCH_UP_MS = 5_000L
    }
}
