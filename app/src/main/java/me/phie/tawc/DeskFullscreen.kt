package me.phie.tawc

/**
 * What a window that fills the main screen does while a [KeyboardAndMouse]
 * are connected, on top of its entry's Start fullscreen (notes/battery.md
 * "Fullscreen with keyboard and mouse").
 */
enum class DeskFullscreen(val key: String) {
    /** They change nothing. */
    OFF("off"),

    /** Android's bars are hidden; the program keeps its normal look. */
    BARS("bars"),

    /** The program is put into its own fullscreen mode as well, as with F11. */
    APP("app");

    companion object {
        val DEFAULT = APP

        fun fromKeyOrNull(key: String?): DeskFullscreen? = entries.firstOrNull { it.key == key }
    }

    /** What one window made of it, which outlives the Activity: Android
     *  recreates that when a keyboard comes or goes. */
    class Window {
        var mode = OFF
            private set

        /** [APP] put it into fullscreen, and nobody has left that since. */
        private var entered = false

        /** [now] applies. Whether the window, which is in [fullscreen] or
         *  not, has to go into it or leave it; null: neither. */
        fun change(now: DeskFullscreen, fullscreen: Boolean): Boolean? {
            if (now == mode) return null
            mode = now
            if (now == APP) {
                entered = !fullscreen
                return true.takeIf { entered }
            }
            return false.takeIf { entered }.also { entered = false }
        }

        /** Whoever changed it: the program, Back or [change]. */
        fun isNow(fullscreen: Boolean) {
            if (!fullscreen) entered = false
        }
    }
}
