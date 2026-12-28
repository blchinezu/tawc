package me.phie.tawc.debloat

/**
 * One Android app of this device, as the debloater lists it
 * (notes/debloater.md). [rating], [description] and [neededBy] come from
 * the public list ([DebloatList]).
 */
data class AndroidApp(
    val pkg: String,
    val label: String,
    /** Came with the device; its original stays there and can be restored. */
    val system: Boolean,
    val state: State,
    val version: String = "",
    val rating: Rating = Rating.UNKNOWN,
    val description: String = "",
    val neededBy: List<String> = emptyList(),
    /** Why TAWC leaves it alone, or null. */
    val kept: Kept? = null,
) {
    enum class State { ON, DISABLED, REMOVED }

    /** To put the worst first; 0: nothing to warn about. */
    val risk: Int
        get() = if (!system) 0 else when (rating) {
            Rating.RECOMMENDED -> 0
            Rating.UNKNOWN -> 1
            Rating.ADVANCED -> 2
            Rating.EXPERT -> 3
            Rating.UNSAFE -> 4
        }

    /** What TAWC itself or the way back needs right now. */
    enum class Kept { TAWC, HOME, KEYBOARD, ANDROID }

    /** How safe the list says removing it is. */
    enum class Rating(val key: String) {
        RECOMMENDED("Recommended"), ADVANCED("Advanced"), EXPERT("Expert"), UNSAFE("Unsafe"), UNKNOWN("");

        companion object {
            fun of(key: String): Rating = entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: UNKNOWN
        }
    }
}

/** What the debloater can do, with [ShellHelper]'s word for it. */
enum class AppAction(val verb: String) {
    DISABLE("disable"), UNINSTALL("uninstall"), ENABLE("enable"), RESTORE("restore");

    fun fits(app: AndroidApp): Boolean = app.kept == null && when (this) {
        DISABLE -> app.state == AndroidApp.State.ON
        ENABLE -> app.state == AndroidApp.State.DISABLED
        UNINSTALL -> app.state != AndroidApp.State.REMOVED
        RESTORE -> app.state == AndroidApp.State.REMOVED
    }

    /** Whether an app that is in [state] afterwards says that this worked. */
    fun worked(state: AndroidApp.State): Boolean = when (this) {
        DISABLE -> state != AndroidApp.State.ON
        UNINSTALL -> state == AndroidApp.State.REMOVED
        ENABLE -> state == AndroidApp.State.ON
        // Some are off until something turns them on.
        RESTORE -> state != AndroidApp.State.REMOVED
    }

    /** Brings an app back. */
    val undoes: Boolean get() = this == ENABLE || this == RESTORE

    companion object {
        /** The actions that do something for at least one of [apps]. */
        fun offered(apps: Collection<AndroidApp>): List<AppAction> = entries.filter { a -> apps.any(a::fits) }
    }
}

/** The chips above the list. */
enum class AppFilter {
    ALL, SAFE, SYSTEM, OWN, DISABLED, REMOVED;

    fun shows(app: AndroidApp): Boolean = when (this) {
        ALL -> true
        // What there is left to do, not what is done.
        SAFE -> app.system && app.rating == AndroidApp.Rating.RECOMMENDED && app.state == AndroidApp.State.ON && app.kept == null
        SYSTEM -> app.system
        OWN -> !app.system
        DISABLED -> app.state == AndroidApp.State.DISABLED
        REMOVED -> app.state == AndroidApp.State.REMOVED
    }

    companion object {
        /** Name, package or description; names that start with [query] first. */
        fun apply(apps: List<AndroidApp>, filter: AppFilter, query: String): List<AndroidApp> {
            val shown = apps.filter(filter::shows)
            val q = query.trim().lowercase()
            if (q.isEmpty()) return shown
            val (first, rest) = shown.partition { it.label.lowercase().startsWith(q) }
            return first + rest.filter {
                it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) || it.description.lowercase().contains(q)
            }
        }
    }
}

/** What to say before [action], the worst first; null: nothing worth a question. */
enum class Warning {
    UNSAFE, EXPERT, ADVANCED, UNKNOWN, UNINSTALL;

    companion object {
        fun of(action: AppAction, apps: Collection<AndroidApp>): Warning? {
            if (action.undoes) return null
            val ratings = apps.filter { it.system }.map { it.rating }.toSet()
            return when {
                AndroidApp.Rating.UNSAFE in ratings -> UNSAFE
                AndroidApp.Rating.EXPERT in ratings -> EXPERT
                AndroidApp.Rating.ADVANCED in ratings -> ADVANCED
                AndroidApp.Rating.UNKNOWN in ratings -> UNKNOWN
                action == AppAction.UNINSTALL -> UNINSTALL
                else -> null
            }
        }
    }
}
