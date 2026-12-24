package me.phie.tawc.camera

/**
 * Which pictures a stream of [fps] takes from a camera that may be
 * faster. It keeps a schedule instead of a smallest gap: pictures reach
 * the camera thread some ms late, each by a different amount, and after
 * a late one the next, in time, would look too early and be lost.
 * A quarter of the interval early still counts. The schedule moves on by
 * a whole interval each time, so the rate on average is never above [fps].
 */
internal class Pace(fps: Int) {
    private val period = 1_000_000_000L / fps
    private var started = false
    private var due = 0L

    fun wants(nowNs: Long): Boolean = !started || nowNs - due >= -period / 4

    /** The picture of [nowNs] was taken. After a gap the schedule starts from there. */
    fun took(nowNs: Long) {
        due = if (started) maxOf(due + period, nowNs) else nowNs + period
        started = true
    }
}
