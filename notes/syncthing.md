# Syncthing

Syncthing in a distro, started from a home screen tile. A tap starts it if needed and opens its web page in a window of its own, already logged in. It keeps syncing in the background, with a notification of its own, until its window is closed or it is stopped. Built in 1.45.0 (2026-12-21); user decisions of 2026-12-21 are marked "(decided)".

Code: `app/src/main/java/me/phie/tawc/syncthing/`. Catalog app: `app/src/main/assets/apps/syncthing/`.

## What the user sees

- Install apps offers Syncthing on Debian sid and Arch Linux ARM (both ship 2.2.0). Ubuntu 24.04's is 1.x, too old for the login token, so `skip: ["ubuntu"]`.
- A Syncthing tile appears wherever `/usr/bin/syncthing` exists on a tawcroot distro, however it was installed. It pins to Android's home screen like any tile.
- Tap: "Starting Syncthing in <distro>" while it starts, then the page in its own window, logged in. A tap while it runs only opens the page, or brings its window forward.
- Only a tap on the tile starts it: never TAWC opening, a boot or an update (decided).
- Several distros can run it at once, each on its own ports (decided).
- Its own notification, never mixed into TAWC's session one (decided).

## The tile

`LauncherEntry.Builtin.SYNCTHING` (`tawc:syncthing`), a built-in like Terminal: pinnable, hideable, full-color logo (`res/drawable-nodpi/ic_syncthing.png`). `LauncherEntry.offeredBuiltins` offers it on tawcroot installs with Syncthing installed.

- The package's own launchers, `syncthing-start.desktop` (runs the daemon behind a launch splash that waits 20 s for a window that never comes) and `syncthing-ui.desktop` (opens the page without logging in), are dropped from the list wherever the tile is offered (`withoutSyncthingLaunchers`). A user's shortcut with one of those ids stays.
- **Edit** (since 1.70.0): the form of a website app without the address, which TAWC sets: name, icon, browser, Only the website (on), Reload after a pause, battery, display and the rest. Stored as overrides of `tawc:syncthing` in the distro it runs in, also when its page is in another distro's browser (`LauncherStore.fields`), and synced like other tiles ([sync.md](sync.md)). Reset brings back the defaults.
- Long-press adds Open in browser (a tab instead of its own window), Stop Syncthing (while it runs) and Uninstall (the `syncthing` package through `uninstall.sh`, after stopping it).
- Tap goes through `EntryLauncher.launch` like any tile, so the distro lock and the ZeroTier start gate apply; `launchBuiltin` then starts `SyncthingActivity` with the gated flag. Pinned shortcuts and the notification take the same path.

## Running it

`Syncthing` (object) does the work; blocking calls run off the main thread, under a lock per distro.

- **First start** (no `config.xml` under `/root/.local/state/syncthing`): `syncthing generate --home=... --gui-user=tawc --gui-password=- --no-port-probing` with a random password on stdin. TAWC never keeps or shows it: the tile logs in with the API key. Then TAWC edits `config.xml` from Android (`SyncthingConfig`): GUI address `127.0.0.1:<port>`, sync port, `startBrowser` off. A config that already exists is used as it is.
- **Ports**: GUI from 8384 and sync from 22000 up, skipping ports other distros' configs use and ports something listens on now (a bind test from the app, which shares the guests' network). A non-default sync port turns `listenAddress default` into its TCP, QUIC and relay parts. Checked in Docker with 2.2.0: GUI on 8385, TCP and QUIC on 22001. A second distro at the same time has no IPv4 local discovery (UDP 21027 is taken), but IPv6 local discovery works (tablet, 2026-12-22); global discovery and relays work regardless.
- **Start**: `exec syncthing serve --home=... --no-browser --no-upgrade 2>&1` through `startInside`. The thread that spawns it stays with it until it ends (`tawc-syncthing-run`): tawcroot arms `PDEATHSIG`, and the kernel's "parent" is the spawning thread, so a pooled one that retired once idle took the monitor along (1.46.0, seen after 94 s). Syncthing's monitor stays on, so a crash or the page's Restart restarts it within the run the user started. Output goes to a 60-line ring for error messages, not to logcat.
- **Ready**: `GET /rest/system/ping` with the config's API key returns 200, up to 60 s (first start makes keys; 2.x migrates an old database on its first launch). Another program on the port (403, or a crash with its log) is an error with Syncthing's last output.
- **Already running** (an earlier TAWC process, or started in a terminal): the ping with this config's key answers, so it is taken over, not started twice: its processes are found with `ProcessScanner` and the root one watched by pid every 10 s. Also done once per app process when a TAWC screen first starts (`adoptRunningOnce`), so the notification and Stop come back; that never starts one.
- **Guest services**: its pid is in `GuestServices`, so TAWC's session notification, the stray count and the distro lock's "something runs" check never count it. ZeroTier's automatic disconnect does count it (`checkIdle`), so syncing over ZeroTier keeps the network up. It takes no `SessionHolds` hold, so PipeWire and the session bus stop when TAWC's session ends, as before.

## Stopping

- Syncthing's notification: Stop, for every running one.
- The tile's long-press: Stop Syncthing, for that distro.
- The page: Actions > Shutdown.
- Closing the page's own window, swiped away or closed by TAWC after its time in the background (user, 2026-12-28; since 1.70.0): `SyncthingPage.windowClosed`, 2 s later unless one is open again. A page opened with Open in browser has no window of its own: Syncthing then runs until it is stopped.
- Exit in a distro's notification closes and stops everything in it, Syncthing included (decided).
- Teardowns: `ProcessScanner.killAllInRootfs` (Exit, uninstall, export, Task manager's stop-all) first calls `Syncthing.stopForTeardown`, unless the caller's `keepGoing` says something new started. A Syncthing start counts as new (`SessionHolds.noteStart`), so one started right after Exit survives Exit's later passes like any program.
- Not stopping it: the page in a normal browser tab, swiping TAWC from recents, the screen going off, the distro lock engaging.

How (`Syncthing.stop`): `POST /rest/system/shutdown` with the API key, up to 10 s (3 s in teardowns), then SIGTERM to its root process (the monitor passes it on), then SIGKILL to every process in its session. Not the process group: Syncthing's worker runs in a group of its own (seen in Docker: monitor pgid 1, worker pgid = its pid, both in one session). A transfer cut short resumes from Syncthing's temporary files.

## Opening the page

- **A window of its own**, only the page (user, 2026-12-27; since 1.63.0): like a website as an app with kiosk on ([launcher.md](launcher.md) "Websites as apps"). `SyncthingPage` makes up that entry (id `tawc:syncthing`) from the tile and its settings, and launches it like any other.
- **Browser**: as for any website of that distro: the default browser (`DefaultBrowser`) if it is in it, else Firefox or Zen, else the first one there. A distro without a browser uses the default browser in another distro (its lock applies too; the window is `tawc:syncthing:<distro>` there, so two distros' pages don't share one). With neither, Android's default browser, never TAWC's own link handler. Until 1.62 it was always the default browser, whatever distro it was in, in a tab.
- **A second tap** brings the window forward as it is, so nothing typed there is lost. It gets a new login link only when it may need one: Syncthing was started by this tap, or the last tap is longer ago than a login lasts unused (`loginMayBeOver`; 10 minutes in a locked distro, else a week). Otherwise the page could be left at a login form whose password nobody knows. Chromium opens another window then.
- **Logged in**: Syncthing 2.2.0's `POST /rest/auth/logintoken` (API key) returns a single-use token valid for 10 s; `/?token=<t>` sets the session cookie and redirects to `/` (checked in Docker, reuse refused). With no GUI user the endpoint is a 404, and the plain address opens.
- **The one-time link** (`LoginTrampoline`): 10 s is too short for a browser that has to start. The browser gets `http://127.0.0.1:<random port>/<24 random bytes>` instead, open for 120 s; only when the browser asks for it is a token fetched, answered with a 302 to the GUI with it. Asked again, it redirects to the plain page; other paths get 404. Other apps share loopback but not the path, which reaches only the browser's command line or Android's VIEW intent.
- **Why a password**: Android shares 127.0.0.1 between all apps. Without one, any app could use the page to share any folder of the distro with a device of its choosing.
- **HTTP from the app**: raw sockets (`LoopbackHttp`, HTTP/1.0). The app's network security config forbids cleartext on purpose (notes/installation.md), and a loopback carve-out isn't worth weakening it for three requests.
- `SyncthingActivity` is transparent and lives only while it starts Syncthing and hands over the link, so the browser always starts from a visible TAWC screen (background activity starts are blocked). `EntryLauncher.launch` returns the lookup still under way for that, as for pinned websites.

## Lock

- The tile, pins and notification all pass `EntryLauncher.launch`'s lock gate.
- A browser keeps its Syncthing session cookie, so it could open the page later without the lock. In a locked distro TAWC sets `sessionCookieDurationS` to 600 before each start (back to 604800 once unlocked, only if it was TAWC's 600). Syncthing renews the session on every request and the open page polls every few seconds, so it ends only 10 minutes after the page was last open. Checked in Docker with an 8 s length: requests every 3 s kept it for 15 s, 10 s idle ended it (requests need the `X-CSRF-Token-<id>` header, or every one is a 403).
- Stopping needs no unlock.

## Notification

`SyncthingService`, a second foreground service next to `SessionService`, up exactly while a Syncthing runs (`Syncthing.serviceStopIfIdle`, the same start/stop discipline as `SessionHolds`, see notes/session-service.md "Start/stop must share the main thread"). Type `specialUse`, subtype `file_sync`: from Android 15 `dataSync` gets 6 hours a day, and TAWC targets 36.

- Channel `tawc_syncthing`, low importance; shown at once (`FOREGROUND_SERVICE_IMMEDIATE`).
- Title "Syncthing", text "Running in Debian sid" or "Running in A and B".
- Tap: the page (`SyncthingActivity` without a distro: the one running, or a list). The gates then start that activity again, with `FLAG_ACTIVITY_MULTIPLE_TASK`: without it Android hands the start to the one still on top, which drops it.
- Swiped away (Android 14+ allows it for ongoing notifications): the delete intent posts it again, since 1.47.1, as for TAWC's own.
- Stop: every running one. Keep awake: a partial wake lock held by this service, off by default, never remembered, dropped when it stops. TAWC's own Keep awake goes with TAWC's notification, which is gone when only Syncthing runs.
- `START_NOT_STICKY`: never started again by itself.

## Files, network, battery

- Syncthing sees the distro's files (`~` is `/root`, default folder `~/Sync`), and Android's shared storage where the distro has the external bind (`/home/android`) and all files access.
- Changes other Android apps make in shared storage may raise no inotify event (FUSE); the periodic rescan (1 h by default, per folder) still catches them.
- tawcroot emulates the rtnetlink calls Android refuses (notes/tawcroot/status.md), so Go's `net.Interfaces` works and Syncthing sees the phone's addresses.
- Screen off and unplugged, the CPU sleeps and syncing pauses, unless Keep awake is on. If LAN discovery turns out to drop with the screen off, add `CHANGE_WIFI_MULTICAST_STATE` and a MulticastLock while it runs; only after measuring.
- Syncthing warns once that it runs as root (TAWC's fake root); harmless.

## Existing installs

Nothing to migrate: the catalog entry, tile and service come with the APK; setup runs at Syncthing's first start in each distro and depends only on whether `config.xml` exists.

## Not done

- Run conditions (Wi-Fi only, charging only) like the Android Syncthing app.
- Syncthing built into the APK on the Android side, like syncthing-android: Go in the build, about 30 MB more APK, no updates with the distro.

## Tests

- Unit: `SyncthingPageTest`, `SyncthingConfigTest` (against the config 2.2.0 generated, `app/src/test/resources/syncthing/config.xml`), `LoginTrampolineTest` (also `LoopbackHttp`), `LauncherEntryTest` (tile offer, launcher filter).
- Docker, Debian sid, 2.2.0 (`tmp/syncthing-probe/`, not kept): CLI flags, generated config, ping with good and bad key, token login and reuse, token endpoint 404 without a user, REST shutdown and SIGTERM leave nothing running, second-distro ports, session renewal.
- Device, Lenovo tablet, 1.46.0, 2026-12-22: install (Debian, Arch), first and later starts, two distros at once with a 340 MB sync between them, Keep awake, taking over one started in a terminal, every way to stop but the page's Shutdown, swiping TAWC away, uninstall. Found and fixed in 1.46.2: the notification's tap did nothing, and Syncthing was killed once its starting thread retired ("Running it", Start). Not tested: distro lock, screen off, Android's default browser (no Linux browser set). A crash of TAWC's process takes Syncthing with it (Android kills the whole group).
- Device, the same tablet, 1.70.1 to 1.70.3, 2026-12-28 ("Edit", "Open in browser", stopping with the window): name, browser and reload changed and reset, still logged in after a reload; stopped 2 to 3 s after its window was swiped away or closed by TAWC; kept running after Back on the splash and as a browser tab. Not tested: the page in another distro's browser, the synced settings (unit test only).
- Device, the same tablet, 1.71.8, 2026-12-28 (process code moved to `tasks/ProcSession.kt`): install, start, stopped with its window in under 3 s, uninstall; a frozen one (`pkill -STOP -x syncthing`) was killed after 15 s, the worker in its own process group too.
- Catalog size: 40 MB on both families (harness, x86_64, fresh bases 2026-12-21).
