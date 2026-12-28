# Linux notifications

Linux apps' desktop notifications (Firefox, Chromium, Electron apps, Thunderbird, `notify-send`) show as Android notifications, and a tap or button press goes back to the app as on a Linux desktop. Code: `app/src/main/java/me/phie/tawc/notify/`, compositor side `compositor/src/notify.rs`. Settings: "Notifications" section (on by default; "Keep notifications after the distro stops", off by default; a button to Android's per-app channel settings).

## Session bus

Apps send notifications over the D-Bus session bus to `org.freedesktop.Notifications` (Desktop Notifications spec 1.2). Before this, TAWC ran no session bus (apps either had none or Debian's `dbus-x11` autolaunched one through X11).

`SessionBus` runs one `dbus-daemon` per distro with TAWC's config (`assets/dbus/session.conf`, copied with `tawc-dbus.sh` and `services/` to the share dir, guest `/usr/share/tawc/dbus/`). It listens on guest `/tmp/bus`, and `RootfsEnv` sets `DBUS_SESSION_BUS_ADDRESS=unix:path=/tmp/bus`. Since 1.6.0 the bus runs whatever the notification setting (`Settings.sessionBus`: always, except in test mode), because it also carries the appearance portal (notes/appearance.md), TAWC's IBus (`org.freedesktop.portal.IBus`, notes/text-input.md "IBus") and GNOME apps' settings; the Notifications switch only decides whether TAWC owns `org.freedesktop.Notifications` (`NotificationServer.setOwnName`, applied live through `SessionBus.notificationsChanged`).

Services start on demand from the distro's own service files (`<standard_session_servicedirs/>`), so dconf can save GNOME apps' settings and gvfs can run the trash. TAWC's `services/` directory comes first and wins: its files run `/bin/false` for names that must not start (the portal, IBus portal and Notifications names TAWC serves itself, the document portal, the accessibility bus, LocalSearch / Tracker file indexing), so calls to those fail at once instead of waiting for a D-Bus timeout or costing battery. Activated services are children of `dbus-daemon`, so they count as `GuestServices`, and they exit with the bus.

Lifetime:
- `UserRootfsSession.startInside` (launcher, Run command, shortcuts) calls `SessionBus.ensure` before the program starts and, off the main thread, waits until the server owns its name (up to about 4 s), because Chromium decides at startup whether a notification server exists. Terminal tabs start it asynchronously. A tap on an app starts it earlier, next to the splash and the compositor (`SessionBus.prepare` from `EntryLauncher.launchGui`), so the first program of a distro waits less. The login shell sources `tawc-dbus.sh`, which execs the daemon. Leftovers of an earlier app process are looked for once per app process and distro.
- When the connection to a running daemon drops, TAWC connects again at once, then after 1 s, 5 s, 30 s and every 5 min (`ReconnectDelay`; a connection that held for 60 s starts over). It never stops the daemon for that while programs run: every GTK program of the distro quits with its bus. Up to 1.49.0 the second loss stopped it.
- The bus and the audio stack are `GuestServices`: their processes don't count as programs. The session service's stray count, ZeroTier's "last distro stopped" check and the bus's own idle check all filter them out. Helpers the bus starts that detach and never quit (gvfsd, dconf-service and a few more, by name in `GuestServices.isHelper`) don't count either; before 1.46.2 a leftover gvfsd kept the bus, TAWC's notification and ZeroTier up, and counted as a running program for the distro lock. Names, not the bus's session: the bus can also start programs with windows, which do count.
- Every 60 s (`ProcessScanner.busyInstalls`, which stops at the first program it finds), a bus whose distro has had no other process for two checks in a row (and is at least 20 s old) stops. When no program is left in any distro, the session service stops all buses before it stops itself. Exit and uninstalling also stop it.
- `tawc-dbus.sh` exits 3 without `dbus-daemon`; the app logs `dbus: no notifications for <distro> until it has dbus-daemon` and retries at most every 30 s.

Packages: new Debian installs get `libnotify4` (`dbus-x11` already brings `dbus-daemon`); Arch-family installs get `dbus` and `libnotify`. Firefox loads libnotify at run time and without it falls back to its own popup window. Chromium and Electron talk D-Bus directly. Distros made before 2026-12-10 lack it: the Firefox and Zen install scripts and `upkeep.sh` add it (1.47.4, [app-installer.md](app-installer.md)). Without it a page's `new Notification` just fires `error`.

## Notification server

The app connects to the bus socket from the host side (`<rootfs>/tmp/bus`) with a small Kotlin D-Bus client (`DBus.kt`: EXTERNAL auth, marshalling, calls, signals; no fd passing). Auth claims uid 0 first, since tawcroot shows same-uid peers to guests as root (`SO_PEERCRED` in `syscalls_socket.c`), then the real uid. `NotificationServer` owns the name and serves `Notify`, `CloseNotification`, `GetCapabilities` (`actions`, `body`, `icon-static`, `persistence`; no `body-markup`, so bodies are plain text), `GetServerInformation` (`TAWC`), plus `Peer.Ping`, `Introspect` and an empty `Properties.GetAll`. Unknown calls get `UnknownMethod`, so no client ever waits for a timeout. Firefox needs `actions` for clickable notifications, Chromium needs `body` and `actions`.

`LinuxNotifications` posts each one:
- Channel per app: key `desktop-entry` hint, else app name; named after the app; group "Linux apps"; `IMPORTANCE_HIGH` (pops up). Users adjust or mute each app in Android's settings.
- Title = summary, text = body, sub-text = app name (plus the distro's when more than one is installed), small icon Tux, large icon from `image-data`, else `image-path`/`image_path`/an absolute `app_icon` (a guest path, confined to the rootfs or `/usr/share/tawc`), else the app's launcher icon.
- Up to 3 buttons from the app's non-`default` actions. `suppress-sound` or low urgency posts silently; a replacement (`replaces_id`) updates in place without alerting again. `expire_timeout` is ignored: Android keeps notifications until dismissed.
- Tag `linux:<distro>:<bus run>`, id = the D-Bus id. Swiping one away sends `NotificationClosed` (reason 2).

### Groups

Every notification of TAWC names a group: one per distro and channel for programs, one per distro for its permanent one, one each for Syncthing, media, operations and ZeroTier. Without a group Android bundles them by itself (the tablet on Android 14 with two of them), and a tap on that bundle is TAWC's launch intent: home opened instead of the page's window, and the page heard nothing (seen 2026-12-27, fixed in 1.62.0). No group has a summary, so Android 14 shows each on its own. Android 16 and newer may bundle them all the same; not checked yet.

## Taps

Every tap and button goes to `NotificationTapActivity`, an invisible trampoline (Android 12+ forbids starting activities from a notification's broadcast). It stays visible while `handleTap` works, because Android lets only an app with a visible window move tasks to the front.

- The sender still connected: the compositor mints an xdg-activation token (`nativeNotificationToken`), the server sends `ActivationToken` then `ActionInvoked` (to the sender only) and `NotificationClosed`. Firefox (through libnotify 0.8+) and Chromium present their window with that token; `request_activation` sees a notification token and moves the window's task to the front. After 1 s, `nativeNotificationFallback` fronts the newest root window of the sender's pid (libnotify's `sender-pid` hint, else `GetConnectionUnixProcessID`), or of its session, unless the token was used. Notifications without a `default` action only get the fallback.
- The sender gone (it exited, or its distro stopped and "keep" is on): the app is started again through the launcher (`desktop-entry`, else the lowercased app name; the ZeroTier start gate applies), or TAWC opens if no entry matches.

When a bus goes away its notifications are removed unless "keep" is on. At app start, with "keep" off, every leftover Linux notification is removed (no bus survives the app process). Turning "keep" off removes those whose bus is gone.

## Media controls

What a Linux program plays is an Android media player too (since 1.57.0): a notification with title, artist, artwork, a seek bar and previous / play / pause / next, which also reach the lock screen, the quick settings and headset buttons. No setting: Android's channel "Media players" (low importance) turns it off.

- `MediaPlayers`, one per bus on `NotificationServer`'s connection, follows the names `org.mpris.MediaPlayer2.*` (MPRIS). Firefox, Zen, Chromium and VLC offer that by themselves. Every signal of a player (`PropertiesChanged`, `Seeked`) has all its properties read again 60 ms later: Firefox signals neither `CanSeek` nor `Position`. Nothing is asked on a timer, since a call wakes a paused program ([battery.md](battery.md)); Android counts the position on by itself.
- `LinuxMedia` has one `MediaSession` and one notification (tag `media:<distro>:<bus run>:<unique name>`) per program, from its first playing until it says "Stopped", ends or is swiped away while paused. After that only playing brings it back.
- Artwork: `mpris:artUrl` as a `file://` path in the distro, confined like notification images. Firefox and Chromium save the page's picture for that. A web address isn't fetched. Without artwork the program's launcher icon. Without a title the file's name (VLC).
- A command first lets a paused program run (`AppPower.wake`): Zen is stopped 60 s after its sound ended, and "play" on the notification has to work after that as well.
- A tap goes through `NotificationTapActivity`: MPRIS `Raise` (Firefox selects the playing tab) and the program's window to the front, the one whose title contains the media's title if there are several, else the one used last.
- A distro with a lock hides the title on Android's lock screen if the user hides sensitive notifications.
- One UI 8.5 shows the player in the quick settings panel, not among the notifications.
- Android 13 and newer take the buttons from the session's `PlaybackState`, older ones from the notification's actions; both are set.
- Still no audio focus: another player's sound doesn't pause Linux programs ([audio.md](audio.md)).

## Testing

- Unit tests (`app/src/test/.../notify/`): marshalling round trips and a hand-built big-endian message, the server against a fake bus over a loopback socket, image conversion, guest path confinement, the service filter.
- `scripts/test-notifications.sh`: TAWC's bus config in a host `dbus-daemon`, the server in the Docker build container (`NotificationBusIT`, skipped without its env vars), and real clients on the host: `notify-send` (taps, buttons, replace, icon), `gdbus` (capabilities, introspection, `image-data`, `CloseNotification`). Needs `dbus-daemon`, `notify-send` (libnotify 0.8+) and `gdbus` on the host.

Verified on the phone (2026-12-10, 1.5.0) with Firefox: notifications, a tap from the background raising the window on the right tab, kept notifications surviving a distro stop and restarting the app on tap. Chromium not tried yet.
