package me.phie.tawc.launcher

/**
 * A program's floating keyboard button (Edit program; notes/text-input.md
 * "Keyboard button"). No setting is automatic: the compositor shows it
 * where TAWC can't see a window's text fields, or not all of them.
 */
enum class KeyboardButtonMode(val key: String) {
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
        fun defaultFor(desktopId: String, chromium: Boolean): KeyboardButtonMode? = when {
            desktopId.removeSuffix(".desktop") in ALWAYS_BY_DEFAULT -> ALWAYS
            chromium -> NEVER
            else -> null
        }
    }
}
