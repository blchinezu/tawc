package me.phie.tawc.pages

import me.phie.tawc.levels.Level
import me.phie.tawc.levels.RunPage
import org.json.JSONArray

/** The four places TAWC's home is made of (notes/home.md). */
enum class Place { APPS, RUNNING, DISTROS, SETTINGS }

/** A page and what it is about, as text for saved state and intents. */
data class Route(val kind: Kind, val a: String = "", val b: String = "", val c: String = "") {
    /** [place]: where it belongs; null: it stays where it is opened. */
    enum class Kind(val place: Place?) {
        APPS(Place.APPS),
        RUNNING(Place.RUNNING),
        DISTROS(Place.DISTROS),
        SETTINGS(Place.SETTINGS),

        /** a: what is typed already. */
        SEARCH(null),
        /** a: distro, b: entry; c: a [NewTile] to be typed in, a new one without b. */
        APP(Place.APPS),
        /** a: distro, b: one of the user's own groups, a new one without; c: a tile a new one starts with. */
        GROUP(Place.APPS),
        /** All groups of the apps; a: distro. */
        GROUPS(Place.APPS),
        /** a: distro or "", b: entry or "", c: [RunPage.key]. */
        RUN(null),

        /** a: distro. */
        DISTRO(Place.DISTROS),
        SYNC(Place.DISTROS),
        REMOTE(Place.DISTROS),
        STORAGE(Place.DISTROS),
        FOLDERS(Place.DISTROS),
        /** b: a program to have ticked, or [InstallAppsPage.WELCOME] after an install. */
        INSTALL_APPS(null),
        SETUP(Place.DISTROS),

        /** a: distro, or "" for those of the device. */
        NETWORKS(null),
        /** a: network. */
        NETWORK(null),
        NETWORK_HISTORY(null),

        /** a: [me.phie.tawc.terminal.Run.id]. */
        LOG(Place.RUNNING),
        /** a: distro, or "" for all. */
        PROCESSES(Place.RUNNING),

        SOUND(Place.SETTINGS),
        NOTIFICATIONS(Place.SETTINGS),
        LINKS(Place.SETTINGS),
        LOCK_PASSWORD(Place.SETTINGS),
        TROUBLESHOOTING(Place.SETTINGS),
        ABOUT(Place.SETTINGS),
    }

    val place: Place?
        get() = when (kind) {
            Kind.RUN -> if (a.isEmpty()) Place.SETTINGS else if (b.isEmpty()) Place.DISTROS else Place.APPS
            Kind.NETWORKS -> if (a.isEmpty()) Place.SETTINGS else Place.DISTROS
            else -> kind.place
        }

    /** The distro it is about. */
    val distro: String?
        get() = when (kind) {
            Kind.APP, Kind.GROUP, Kind.GROUPS, Kind.RUN, Kind.DISTRO, Kind.SYNC, Kind.REMOTE, Kind.STORAGE, Kind.FOLDERS, Kind.INSTALL_APPS, Kind.NETWORKS, Kind.PROCESSES -> a.ifEmpty { null }
            else -> null
        }

    /** On a wide window it is a pane beside the apps. */
    val besideApps: Boolean get() = kind == Kind.APP || kind == Kind.GROUP || kind == Kind.GROUPS

    fun encode(): String = JSONArray(listOf(kind.name, a, b, c)).toString()

    companion object {
        fun decode(text: String?): Route? = runCatching {
            val o = JSONArray(text ?: return null)
            Route(Kind.valueOf(o.getString(0)), o.optString(1), o.optString(2), o.optString(3))
        }.getOrNull()

        fun of(place: Place): Route = Route(Kind.valueOf(place.name))

        fun run(level: Level, page: RunPage): Route = when (level) {
            Level.Everywhere -> Route(Kind.RUN, c = page.key)
            is Level.Distro -> Route(Kind.RUN, level.distro, "", page.key)
            is Level.Tile -> Route(Kind.RUN, level.distro, level.entry, page.key)
        }

        fun distro(id: String): Route = Route(Kind.DISTRO, id)

        fun app(distro: String, entry: String): Route = Route(Kind.APP, distro, entry)
    }

    /** Of [Kind.RUN]. */
    val level: Level get() = if (a.isEmpty()) Level.Everywhere else if (b.isEmpty()) Level.Distro(a) else Level.Tile(a, b)
}
