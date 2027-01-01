# Distro lock

A distro can be locked behind the fingerprint or Android's screen lock, or a password of TAWC's where there is no screen lock ("Ask before opening" on the distro's page; `Installation.locked`, written only when true, so older records read as unlocked and need no migration). Added in 1.44.0.

## What asks

Everything that opens the distro or starts something in it, unless something of it already runs:

- TAWC's home for it: Apps, its page and its processes show only the lock with Unlock. The other places name it, but not what is in it.
- Every program start: `EntryLauncher.launch`, so app tiles, home screen icons (`ShortcutLaunchActivity`), links for the default Linux browser (`OpenLinkActivity`), and a splash's Relaunch. An SSH connection made again in its window asks as well.
- Remote access's Start, and Export and Delete on the distro's page.

Turning the lock off asks too; turning it on doesn't, but has the user choose the lock password where one is needed (`DistroLock.prepare`).

## The lock password

For devices without a screen lock (`KeyguardManager.isDeviceSecure`), since 1.75.0; until then what was locked opened freely there. One for all locks of the device (`LockPassword`, `files/lock-password`; `LockPasswordTest`), at least 4 characters.

- **Set** when something is locked on such a device, or in Settings, This device, also on a phone with a screen lock. Changing it asks for the old one, or for the screen lock where there is one.
- **Kept** as PBKDF2-HMAC-SHA256 with 200,000 rounds and a salt, never as text. It can't be recovered: whoever forgot it sets a new one on a device with a screen lock and has that synced, or loses TAWC's data.
- **Synced** by every distro with sync on, encrypted as everything there ([sync.md](sync.md)); the newest counts on all devices. A device with a screen lock keeps it and passes it on, and goes on asking for the screen lock.
- **Something locked but no password known**, because a lock came by sync or the screen lock was removed: the first opening has the user choose one. There is nothing to check against until then.
- **A screen lock set up later** takes over only after the password was given once more (`usedHere`): anybody holding an open device could set one up.
- **Hidden while typed**, as every password in TAWC: they all use `ui/PasswordEdit`, which starts with dots each time it is shown and again after TAWC was left. Never set up a password field by hand: `isSingleLine` after the input type shows the text, which it did in the lock password and the sync passphrase up to 1.76.2.
- **Wrong tries**: from the fifth on, each costs 30 s (`LockTries`), counted while TAWC's process lives. With passwords of KeePassXC databases behind it, the fifth in a row deletes those ([keepassxc.md](keepassxc.md)), and it needs at least 8 characters.

## Tiles

A tile can have a lock of its own, with the distro locked or not (since 1.74.5): a switch on the app's page, for programs, websites, SSH connections, the Terminal and Syncthing (`EntryFields.locked`). It is synced with the tile, unlike the distro's.

- **Asks**: every start through `EntryLauncher.launch` (`DistroLock.Tile`), an SSH connection made again in its window, and always the app's page, which could take the lock off. With both locks one answer opens both.
- **Doesn't ask** while something of the tile is up (`isTileUp`: a window, a splash, a terminal whose program still runs), as for a distro, or until TAWC leaves the foreground after an unlock. A process scan doesn't count here: it can't tell tiles apart.
- **Recents** keep no picture of its windows (Android 13 and newer).
- **"Through an entry machine"** fills in the last entry machine with its password. If that is a locked tile's, the form asks before it does (`LauncherEntries.LastEntry`).
- **It guards the tile, not the program.** What is open in the distro can still start the same program: a shell can run `ssh` with a key of the distro, the browser has a website's login, and the Terminal's lock doesn't cover new tiles with a command. Only passwords saved in an SSH tile are out of reach.

### Asking again

"Also ask when coming back to it" (`EntryFields.lockAgain`, off by default, only with the lock; since 1.74.6), since terminals stay open in the background.

- The tile is unlocked for as long as a window of it is on the screen (`TileWindows`, unit-tested): once the last one has stopped, its next opening asks, whether by a tap on the tile, the card, a notification or a link. Behind TAWC's home or another window counts, so does the screen turning off. A window beside another in split screen stays unlocked, so does one under a dialog.
- `LockCover` goes over the window as it stops, so the way back never shows its content, and lies above the Activity's own view, which can't have the focus meanwhile: no key, on-screen keyboard, touch, mouse or pen reaches the program. Back moves the window to the background. What runs in it goes on, by its battery choices.
- It asks when the window is resumed. After a cancel it stays, and a tap asks again.
- A tap on the tile asks before the window comes forward, which then doesn't ask a second time.
- An SSH window that has not connected yet has no cover: the start asked.

## Open, unlocked, locked again

`DistroLock.allows`: not guarded, or open now (`isOpenNow`): granted, or a terminal, window or live launch of it is up. When that says no, a process scan (`hasPrograms`, TAWC's helpers left out by `ProcessScanner.busyInstalls`; what can't be read doesn't count) catches programs started from a shell that is gone, before anything is asked.

An unlock (or finding it running, or showing its home while it is) grants the distro until TAWC leaves the foreground: `DistroLock.foregroundTracker` counts started activities and drops every grant when the last one stops (home button, another app, screen off), but not for a rotation. After that, only a running program keeps it open. Android's own PIN screen is another app's activity, so a PIN prompt also drops the grants of other distros; they ask again next time unless they run.

Recents keeps no picture of MainActivity while the open distro is locked (`setRecentsScreenshotEnabled(false)`, Android 13 and newer). Neither does it of its terminal windows. Its programs' windows keep theirs, unless "Blur in recent apps" is on ([battery.md](battery.md)).

## The prompt

`DistroLock.authenticate` picks between the password's dialog (`LockPasswordDialog`, over any activity) and Android's: the framework `BiometricPrompt` (no AndroidX dependency) with `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` on Android 11 and newer, `setDeviceCredentialAllowed(true)` on 10. Weak biometrics (most face unlock) don't count. Starts from outside the home go through `DistroLock.runWhenUnlocked` and `UnlockActivity` (transparent, `taskAffinity=""` so a home screen icon doesn't bring TAWC's home forward), like the ZeroTier start gate (`ZtGate`). A cancel drops the start. For a KeePassXC with saved passwords the prompt takes only the fingerprint at first, since that opens its databases too ([keepassxc.md](keepassxc.md)).

## Not covered

- Spawns that don't come from the UI: Linux programs starting others, the debug exec broker, ssh logins while Remote access already runs.
- Notifications: they only exist while the distro runs.
- An imported export doesn't carry the lock.
- Remote folders have a question of their own when they are mounted ([remote-folders.md](remote-folders.md)), also in a distro without a lock. One just answered counts for the folders that are always mounted (`DistroLock.answered`).
