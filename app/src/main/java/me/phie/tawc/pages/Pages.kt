package me.phie.tawc.pages

/** Makes the page of [route]. */
fun makePage(host: PageHost, route: Route): Page = when (route.kind) {
    Route.Kind.APPS -> AppsPage(host, route)
    Route.Kind.RUNNING -> RunningPage(host, route)
    Route.Kind.DISTROS -> DistrosPage(host, route)
    Route.Kind.SETTINGS -> SettingsPage(host, route)
    Route.Kind.SEARCH -> SearchPage(host, route)
    Route.Kind.APP -> if (route.c.isEmpty()) AppPage(host, route) else TileFormPage(host, route)
    Route.Kind.RUN -> RunSettingsPage(host, route)
    Route.Kind.DISTRO -> DistroPage(host, route)
    Route.Kind.SYNC -> SyncPage(host, route)
    Route.Kind.REMOTE -> RemotePage(host, route)
    Route.Kind.STORAGE -> StoragePage(host, route)
    Route.Kind.INSTALL_APPS -> InstallAppsPage(host, route)
    Route.Kind.SETUP -> SetupPage(host, route)
    Route.Kind.NETWORKS -> NetworksPage(host, route)
    Route.Kind.NETWORK -> NetworkPage(host, route)
    Route.Kind.NETWORK_HISTORY -> NetworkHistoryPage(host, route)
    Route.Kind.LOG -> LogPage(host, route)
    Route.Kind.PROCESSES -> ProcessesPage(host, route)
    Route.Kind.SOUND -> SoundPage(host, route)
    Route.Kind.NOTIFICATIONS -> NotificationsPage(host, route)
    Route.Kind.LINKS -> LinksPage(host, route)
    Route.Kind.LOCK_PASSWORD -> LockPasswordPage(host, route)
    Route.Kind.TROUBLESHOOTING -> TroubleshootingPage(host, route)
    Route.Kind.ABOUT -> AboutPage(host, route)
}
