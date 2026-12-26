# Distro lock

A distro can be locked behind the fingerprint or Android's screen lock (Settings, the distro card: "Lock with fingerprint or screen lock"; `Installation.locked`, written only when true, so older records read as unlocked and need no migration). Added in 1.44.0.

## What asks

Everything that opens the distro or starts something in it, unless something of it already runs:

- TAWC's home for it: `MainActivity.refresh` shows a locked pane (`Pane.Locked`: name, lock, Unlock) instead of `DistroHome`, and asks at once. A terminal launch (`commandIntent`) waits in `queuedCommand` until it opens.
- Every program start: `EntryLauncher.launch`, so app tiles, home screen icons (`ShortcutLaunchActivity`), links for the default Linux browser (`OpenLinkActivity`), the task manager tile and a splash's Relaunch.
- Remote access's Start, and Export and Delete in distro info.

Turning the lock off asks too; turning it on doesn't. Without a screen lock on the phone (`KeyguardManager.isDeviceSecure`) there is nothing to ask for, so a locked distro opens freely; removing the screen lock takes the credential anyway. The checkbox is off and says so then.

## Open, unlocked, locked again

`DistroLock.allows`: not guarded, or open now (`isOpenNow`): granted, or a terminal, window or live launch of it is up. When that says no, a process scan (`hasPrograms`, TAWC's helpers left out by `ProcessScanner.busyInstalls`; what can't be read doesn't count) catches programs started from a shell that is gone, before anything is asked.

An unlock (or finding it running, or showing its home while it is) grants the distro until TAWC leaves the foreground: `DistroLock.foregroundTracker` counts started activities and drops every grant when the last one stops (home button, another app, screen off), but not for a rotation. After that, only a running program keeps it open. Android's own PIN screen is another app's activity, so a PIN prompt also drops the grants of other distros; they ask again next time unless they run.

Recents keeps no picture of MainActivity while the open distro is locked (`setRecentsScreenshotEnabled(false)`, Android 13 and newer). Its programs' windows keep theirs, unless "Blur in recent apps" is on ([battery.md](battery.md)).

## The prompt

`DistroLock.authenticate`: the framework `BiometricPrompt` (no AndroidX dependency) with `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` on Android 11 and newer, `setDeviceCredentialAllowed(true)` on 10. Weak biometrics (most face unlock) don't count. Starts from outside the home go through `DistroLock.runWhenUnlocked` and `UnlockActivity` (transparent, `taskAffinity=""` so a home screen icon doesn't bring TAWC's home forward), like the ZeroTier start gate (`ZtGate`). A cancel drops the start.

## Not covered

- Spawns that don't come from the UI: Linux programs starting others, the debug exec broker, ssh logins while Remote access already runs.
- Notifications: they only exist while the distro runs.
- An imported export doesn't carry the lock.
