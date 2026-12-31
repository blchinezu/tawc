package me.phie.tawc.launcher

/**
 * How a launched app's window starts, per level (notes/levels.md; [OFF]
 * unless one says otherwise). Applies to the window that maps into the
 * launch's splash task.
 */
enum class StartFullscreen(val key: String) {
    /** A normal window. */
    OFF("off"),

    /** Android's status and navigation bars hidden for the task; the app
     *  keeps its normal look (Firefox keeps tabs and address bar). */
    BARS("bars"),

    /** Like F11: the window starts fullscreen, so Android's bars hide and
     *  the app goes into its own fullscreen mode. Back or the app's own
     *  exit (F11) leave it. */
    APP("app");

    companion object {
        fun fromKeyOrNull(key: String?): StartFullscreen? = entries.firstOrNull { it.key == key }
    }
}
