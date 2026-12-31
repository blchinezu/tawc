package me.phie.tawc.launcher

/**
 * The floating keyboard button, per level (notes/levels.md;
 * notes/text-input.md "Keyboard button"), [AUTOMATIC] unless one says
 * otherwise.
 */
enum class KeyboardButtonMode(val key: String) {
    /** The compositor shows it where TAWC can't see a window's text fields,
     *  or not all of them; [defaultFor] knows some programs. */
    AUTOMATIC("auto"),
    ALWAYS("always"),
    NEVER("never");

    companion object {
        /** Programs whose need the compositor can't see: Remmina's remote
         *  screen is a plain Wayland window that takes keys only. */
        private val ALWAYS_BY_DEFAULT = setOf("org.remmina.Remmina")

        fun fromKeyOrNull(key: String?): KeyboardButtonMode? = entries.firstOrNull { it.key == key }

        /**
         * What automatic means for [desktopId] beyond the compositor's view.
         * A Chromium-family program ([chromium], the launcher's check) never
         * needs it: TAWC's GTK module serves it on X11, but connects only
         * when a text field first takes focus, so until then the compositor
         * would take its window for one without an input method.
         */
        fun defaultFor(desktopId: String, chromium: Boolean): KeyboardButtonMode = when {
            desktopId.removeSuffix(".desktop") in ALWAYS_BY_DEFAULT -> ALWAYS
            chromium -> NEVER
            else -> AUTOMATIC
        }
    }
}
